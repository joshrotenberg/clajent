(ns clajent.proc
  "Direct-child subprocess ownership and bounded byte-prefix capture. No shell,
  registry, provider handle, persisted PID control, retry or process-tree claim."
  (:refer-clojure :exclude [await run!])
  (:require [clajent.internal.tools :as tools]
            [clajent.internal.toolkit :as t]
            [clajent.internal.process :as worker]
            [clojure.java.io :as io] [clojure.string :as str])
  (:import [java.io ByteArrayOutputStream InputStream]
           [java.nio ByteBuffer]
           [java.nio.charset StandardCharsets CodingErrorAction CharacterCodingException]
           [java.util.concurrent TimeUnit]))

(defn plan
  "Validate passive intent. Required :argv vector and absolute existing :cwd.
  Environment strings overlay the inherited environment. Each stream retains
  at most :stdout-limit-bytes/:stderr-limit-bytes (1 MiB default, 0..16 MiB).
  Optional positive :deadline-ms covers launch/running time; cleanup has separate
  :termination-grace-ms (500), :force-wait-ms (1000), :drain-ms (500) budgets.
  Stdin is closed; this API does not provide an interactive input channel."
  [options]
  (t/options! options #{:argv :cwd :env :stdout-limit-bytes :stderr-limit-bytes
                        :deadline-ms :termination-grace-ms :force-wait-ms :drain-ms})
  (t/data! options)
  (let [argv (:argv options) cwd (:cwd options)
        defaults {:env {} :stdout-limit-bytes 1048576 :stderr-limit-bytes 1048576
                  :termination-grace-ms 500 :force-wait-ms 1000 :drain-ms 500}
        result (merge defaults options)]
    (when-not (and (vector? argv) (seq argv)
                   (every? #(and (string? %) (not (str/includes? % "\u0000"))) argv))
      (t/invalid! "argv must contain an executable and literal string arguments" {:argument :argv}))
    (t/text! (first argv) :executable)
    (when (nil? cwd)
      (t/invalid! ":cwd is required: an absolute directory" {:argument :cwd}))
    (t/text! cwd :cwd)
    (when-not (and (.isAbsolute (io/file cwd)) (.isDirectory (io/file cwd)))
      (t/invalid! "cwd must be an absolute existing directory" {:argument :cwd}))
    (when-not (and (map? (:env result))
                   (every? (fn [[k v]] (and (string? k) (not (str/blank? k))
                                            (not (re-find #"[=\u0000]" k)) (string? v)
                                            (not (str/includes? v "\u0000")))) (:env result)))
      (t/invalid! "env must overlay names with string values" {:argument :env}))
    (doseq [key [:stdout-limit-bytes :stderr-limit-bytes]]
      (t/integer! (get result key) 0 16777216 key))
    (doseq [key [:termination-grace-ms :force-wait-ms :drain-ms]]
      (t/integer! (get result key) 0 60000 key))
    (when (contains? result :deadline-ms)
      (t/integer! (:deadline-ms result) 1 Long/MAX_VALUE :deadline-ms))
    result))

(def ^:private marker (Object.))
(defn- owner! [handle]
  (when-not (identical? marker (::marker (meta handle)))
    (t/invalid! "Expected a Clajent subprocess handle" {}))
  (meta handle))
(defn- elapsed [begun] (quot (- (System/nanoTime) begun) 1000000))
(defn- message [^Throwable error]
  (try (or (.getMessage error) (.getName (class error)))
       (catch Throwable _ "Unprintable subprocess failure")))
(defn- buffer [maximum]
  {:lock (Object.) :bytes (ByteArrayOutputStream. (int (min 8192 maximum)))
   :state (atom {:bytes-seen 0 :eof? false :sealed? false}) :limit maximum})
(defn- view [{:keys [lock bytes state limit]}]
  (locking lock
    (let [raw (.toByteArray ^ByteArrayOutputStream bytes)
          loss? (try (.decode (doto (.newDecoder StandardCharsets/UTF_8)
                               (.onMalformedInput CodingErrorAction/REPORT)
                               (.onUnmappableCharacter CodingErrorAction/REPORT))
                             (ByteBuffer/wrap raw)) false
                     (catch CharacterCodingException _ true))]
      (-> (dissoc @state :sealed?)
          (assoc :text (String. ^bytes raw StandardCharsets/UTF_8) :limit-bytes limit
                 :bytes-retained (alength raw) :truncated? (> (:bytes-seen @state) (alength raw))
                 :decode-loss? loss?)))))
(defn- seal! [{:keys [lock state]}] (locking lock (swap! state assoc :sealed? true)))
(defn- read-stream! [^InputStream in {:keys [lock state bytes limit]}]
  (let [chunk (byte-array 8192)]
    (loop []
      (when-not (:sealed? @state)
        (let [n (.read in chunk)]
          (locking lock
            (when-not (:sealed? @state)
              (if (= -1 n) (swap! state assoc :eof? true)
                (do (swap! state update :bytes-seen + n)
                    (.write ^ByteArrayOutputStream bytes chunk 0
                            (int (min n (- limit (.size ^ByteArrayOutputStream bytes)))))))))
          (when (pos? n) (recur)))))))
(defn- launch! [request]
  (let [builder (doto (ProcessBuilder. ^java.util.List (:argv request))
                  (.directory (io/file (:cwd request))))]
    (doseq [[k v] (:env request)] (.put (.environment builder) k v))
    (.start builder)))
(defn- destroy! [^Process child] (.destroy child))
(defn- force! [^Process child] (.destroyForcibly child))
(defn- close-stream! [stream] (.close ^java.io.Closeable stream))

(defn- request-stop! [{::keys [lock control state child]} reason]
  (locking lock
    (when-not (or (:finished? @control) (:collecting? @control) (:stop @control)
                  (and @child (not (.isAlive ^Process @child))))
      (swap! control assoc :stop reason)
      (swap! state assoc :status :stopping)
      (swap! state update :process assoc :stop-reason reason)
      true)))
(defn cancel!
  "Request cancellation once, promptly. False after settlement, a prior stop,
  collection beginning or an observed direct-child exit. A request is not proof
  of termination."
  [handle] (boolean (request-stop! (owner! handle) :cancelled)))

(defn snapshot "Plain live facts; settled snapshots are frozen."
  [handle]
  (let [{::keys [lock state control begun stdout stderr]} (owner! handle)]
    (locking lock
      (if (:finished? @control) @state
        (assoc @state :elapsed-ms (elapsed begun) :stdout (view stdout) :stderr (view stderr))))))
(defn await
  "Bound only this wait. A :pending receipt never cancels or changes a deadline."
  [handle timeout-ms]
  (let [{::keys [state]} (owner! handle)]
    (t/integer! timeout-ms 0 Long/MAX_VALUE :timeout-ms)
    (deref handle timeout-ms {:id (:id @state) :status :pending})))

(defn- terminate-child! [^Process child request diagnostic!]
  (if-not (.isAlive child) {:termination :already-exited :force-requested? false}
    (let [signal! (fn [stage f] (try (f child)
                                    (catch Throwable e (diagnostic! {:stage stage :message (message e)}))))]
      (signal! :destroy destroy!)
      (if (.waitFor child (:termination-grace-ms request) TimeUnit/MILLISECONDS)
        {:termination :exited-after-terminate :force-requested? false}
        (do (signal! :force force!)
            (when-not (.waitFor child (:force-wait-ms request) TimeUnit/MILLISECONDS)
              (diagnostic! {:stage :force-wait :message "Direct child remains alive after forced wait"}))
            {:termination (if (.isAlive child) :still-alive :forced) :force-requested? true})))))

(defn- safe-view [capture]
  (try (view capture)
       (catch Throwable error
         {:text nil :capture-error (message error) :eof? (:eof? @(:state capture))
          :bytes-seen (:bytes-seen @(:state capture)) :limit-bytes (:limit capture)
          :bytes-retained nil :truncated? nil :decode-loss? nil})))

(defn- settle-cleanup-failure!
  "Fallback starts no threads and repeats no native mutation. Unknown cleanup
  facts stay unknown; retain stop intent and the first execution error."
  [{::keys [lock control state child stdout stderr begun]} completion primary-cell diagnostics failure]
  (doseq [capture [stdout stderr]] (try (seal! capture) (catch Throwable _ nil)))
  (locking lock
    (when-not (:finished? @control)
      (let [primary @primary-cell process @child
            facts (try (let [alive? (boolean (and process (.isAlive ^Process process)))]
                         {:alive? alive? :exit-code (when (and process (not alive?)) (.exitValue ^Process process))
                          :phase (if alive? :stop-failed (if process :exited :not-started))})
                       (catch Throwable error {:alive? nil :exit-code nil :phase :unknown
                                               :observation-error (message error)}))
            stop (:stop @control) duration (elapsed begun)
            error (or (case stop :cancelled {:kind :cancelled} :deadline {:kind :deadline} nil)
                      primary {:kind :cleanup})
            result (-> @state
                       (assoc :status (case stop :cancelled :cancelled :deadline :timed-out :failed)
                              :error error :execution-error primary
                              :stdout (safe-view stdout) :stderr (safe-view stderr) :capture-complete? false
                              :duration-ms duration :elapsed-ms duration :finished-at (t/now)
                              :cleanup {:status :failed :settlement-failed? true
                                        :errors (conj diagnostics {:stage :settlement :message (message failure)})
                                        :pending-readers nil :pending-closes nil :drain-timed-out? nil})
                       (update :process merge facts))]
        (reset! state result)
        (swap! control assoc :finished? true)
        (deliver completion result)))))

(defn start!
  "Start exactly one owned direct child asynchronously; return a derefable handle.
  Invalid intent throws before launch; launch/runtime/nonzero failures are data.
  Both streams drain independently after byte-prefix limits are reached.
  Check capture truncation/decode loss separately from exit status: a descendant
  can hold the pipes after the child exits, and rendered text may hold U+FFFD."
  [options]
  (let [request (plan options) begun (System/nanoTime) completion (promise)
        lock (Object.) control (atom {:stop nil :finished? false}) child (atom nil)
        stdout (buffer (:stdout-limit-bytes request)) stderr (buffer (:stderr-limit-bytes request))
        state (atom {:id (t/id) :status :starting :request request :started-at (t/now)
                     :process {:pid nil :start-instant nil :phase :not-started :alive? false :exit-code nil}})
        owner {::marker marker ::lock lock ::control control ::state state ::child child
               ::stdout stdout ::stderr stderr ::begun begun}
        handle (with-meta completion owner)
        diagnostics (atom [])
        diagnostic! #(swap! diagnostics (fn [xs] (vec (take-last 16 (conj xs %)))))
        primary (atom nil) streams (atom []) readers (atom []) drain-timeout? (atom false)
        termination-attempted? (atom false)]
    (worker/daemon!
      (str "clajent-proc-" (:id @state))
      (fn []
       (try
        (try
          (when (locking lock
                  (when (and (:deadline-ms request) (>= (elapsed begun) (:deadline-ms request)))
                    (request-stop! owner :deadline))
                  (when-not (:stop @control)
                    (swap! control assoc :launch-admitted? true)
                    (swap! state update :process assoc :phase :launching)
                    true))
            (let [^Process process (launch! request)]
              (reset! child process)
              (let [instant (.orElse (.startInstant (.info (.toHandle process))) nil)]
                (locking lock
                  (swap! state update :process merge
                         {:pid (.pid process) :start-instant (some-> instant str)
                          :phase (if (:stop @control) :stopping :running) :alive? (.isAlive process)})
                  (when-not (:stop @control) (swap! state assoc :status :running))))
              (reset! streams [(.getInputStream process) (.getErrorStream process) (.getOutputStream process)])
              (reset! readers
                      (mapv (fn [label stream capture]
                              (worker/daemon! (str "clajent-proc-" (name label) "-" (:id @state))
                                (fn []
                                  (try (read-stream! stream capture)
                                       (catch Throwable error
                                         (let [recorded? (locking (:lock capture)
                                                           (when-not (:sealed? @(:state capture))
                                                             (swap! (:state capture) assoc :read-error (message error))
                                                             (compare-and-set! primary nil {:kind :stream-error :stream label :message (message error)})
                                                             true))]
                                           (when recorded? (request-stop! owner :stream-error))))))))
                            [:stdout :stderr] (take 2 @streams) [stdout stderr]))
              (close-stream! (nth @streams 2))
              (loop []
                (when (.isAlive process)
                  (when (and (:deadline-ms request) (>= (elapsed begun) (:deadline-ms request)))
                    (request-stop! owner :deadline))
                  (if (:stop @control)
                    (do (reset! termination-attempted? true)
                        (swap! state update :process assoc :phase :stopping)
                        (swap! state update :process merge (terminate-child! process request diagnostic!)))
                    (do (.waitFor process 10 TimeUnit/MILLISECONDS) (recur)))))
              (swap! state update :process assoc :phase :draining :alive? (.isAlive process)
                     :exit-code (when-not (.isAlive process) (.exitValue process)))
              (let [drain-begun (System/nanoTime)]
                (loop []
                  (when (and (not-every? realized? @readers) (< (elapsed drain-begun) (:drain-ms request)))
                    (Thread/sleep 2) (recur))))
              (reset! drain-timeout? (not-every? realized? @readers))))
          (catch Throwable error
            (locking lock
              (swap! control assoc :collecting? true)
              (compare-and-set! primary nil {:kind (if @child :transport :executable) :message (message error)})))
          (finally
            (locking lock (swap! control assoc :collecting? true))
            (when-let [^Process process @child]
              (when (and (.isAlive process) (compare-and-set! termination-attempted? false true))
                (try (swap! state update :process merge (terminate-child! process request diagnostic!))
                     (catch Exception e (diagnostic! {:stage :termination :message (message e)})))))
            (doseq [capture [stdout stderr]] (seal! capture))
            ;; Native close can itself block behind a reader. Do not wait forever;
            ;; retain pending-close/reader facts rather than claiming containment.
            (let [closers (mapv (fn [stream]
                                  (worker/daemon! "clajent-proc-close"
                                    #(try (close-stream! stream)
                                          (catch Exception e {:stage :stream-close :message (message e)})))) @streams)
                  close-begun (System/nanoTime)]
              (loop []
                (when (and (not-every? realized? closers) (< (elapsed close-begun) (:drain-ms request)))
                  (Thread/sleep 2) (recur)))
              (let [pending (count (remove realized? closers))
                    errors (into @diagnostics
                                 (keep #(when (realized? %)
                                          (let [{:keys [value exception]} @%]
                                            (or value (when exception {:stage :stream-close :message (message exception)})))))
                                 closers)
                    out (view stdout) err (view stderr)
                    process @child alive? (boolean (and process (.isAlive ^Process process)))
                    exit (when (and process (not alive?)) (.exitValue ^Process process))
                    complete? (and (or (nil? process) (and (:eof? out) (:eof? err))) (not @drain-timeout?))
                    cleanup {:status (cond (or alive? (seq errors)) :failed
                                           (or (pos? pending) (not complete?)) :incomplete :else :completed)
                             :errors errors :pending-closes pending
                             :pending-readers (count (remove realized? @readers))
                             :drain-timed-out? @drain-timeout?}]
                (locking lock
                  (let [stop (:stop @control)
                        error (or (case stop :cancelled {:kind :cancelled} :deadline {:kind :deadline} nil)
                                  @primary
                                  (when (and (some? exit) (not (zero? exit))) {:kind :nonzero-exit :exit-code exit})
                                  (when-not (= :completed (:status cleanup)) {:kind :cleanup}))
                        status (case stop :cancelled :cancelled :deadline :timed-out (if error :failed :completed))
                        duration (elapsed begun)
                        result (-> @state
                                   (assoc :status status :error error :execution-error @primary
                                          :stdout out :stderr err :cleanup cleanup
                                          :capture-complete? complete? :finished-at (t/now)
                                          :duration-ms duration :elapsed-ms duration)
                                   (update :process merge {:phase (if alive? :stop-failed (if process :exited :not-started))
                                                           :alive? alive? :exit-code exit}))]
                    (swap! control assoc :finished? true)
                    (reset! state result)
                    (deliver completion result)))))))
        (catch Throwable error
          (settle-cleanup-failure! owner completion primary @diagnostics error)))))
    handle))

(defn run! "Start and collect one child. A nonzero exit remains a structured result."
  [request] @(start! request))
