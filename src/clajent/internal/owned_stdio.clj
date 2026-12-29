(ns clajent.internal.owned-stdio
  "Shared owned JSON-line process and bounded queues; protocol routing stays native."
  (:require [clajent.internal.hermetic :as hermetic]
            [clajent.internal.jsonl :as jsonl]
            [clajent.internal.process :as process]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.util UUID)
           (java.util.concurrent ArrayBlockingQueue TimeUnit)
           (java.util.concurrent.atomic AtomicLong)))

(def write-capacity 64)
(def message-capacity 64)
(def idle-frame-limit 256)
(def idle-request-limit
  "Hard cap on server requests held while idle. They are rare and each waits on
  an answer, so none is evicted; one past the cap closes the session."
  1024)

(defn- error [connection kind reason]
  {:kind kind :transport (:transport connection) :reason reason})

(defn- summary-error [cause]
  (when cause
    (cond-> (select-keys cause [:kind :transport :reason :stream :limit-bytes :observed-bytes])
      (get-in cause [:rpc-error "code"]) (assoc :rpc-code (get-in cause [:rpc-error "code"])))))

(defn snapshot [{:keys [state lock writes messages]}]
  (locking lock
    (let [s @state stderr (:stderr s)]
      (assoc (dissoc s :pending-writes :stderr) :close-error (summary-error (:close-error s))
             :pending-write-count (count (:pending-writes s))
             :attempted-write-count (count (filter :attempted? (vals (:pending-writes s))))
             :write-capacity write-capacity :message-capacity message-capacity
             :stderr-preview (subs stderr (max 0 (- (count stderr) 512)))
             :queued-writes (.size ^ArrayBlockingQueue writes)
             :queued-messages (.size ^ArrayBlockingQueue messages)))))

(defn close!
  "Close admission and pending waits now; owned-child cleanup completes via :done.
  A write already attempted can have remote effects. First cause is retained."
  ([connection] (close! connection (error connection :cancelled :local-close)))
  ([{:keys [state lock writes on-close!]} cause]
   (locking lock
     (when-not (:closed? @state)
       (let [pending (:pending-writes @state)]
         (swap! state assoc :closed? true :phase :closing :close-error cause :pending-writes {})
         (on-close! cause)
         (.clear ^ArrayBlockingQueue writes)
         (doseq [[_ {:keys [written attempted?]}] pending]
           (deliver written {:status :closed :attempted? attempted? :error cause})))
       true))))

(defn- fail! [connection throwable reason]
  (close! connection
          (if (#{:protocol :output-limit} (:kind (ex-data throwable)))
            (assoc (ex-data throwable) :transport (:transport connection))
            (error connection :transport reason))))

(defn- enqueue! [{:keys [state lock writes] :as connection} native admit! commit!]
  ;; Encode before registration in the queue; serialization failure never sends.
  (let [text (try (json/write-str native)
                  (catch Exception e
                    (throw (ex-info "JSON value cannot be serialized"
                                    (error connection :invalid-input :serialization) e))))
        bytes (.getBytes ^String text "UTF-8")]
    (when (> (alength bytes) jsonl/frame-limit-bytes)
      (throw (ex-info "JSON-line write exceeds frame limit"
                      (assoc (error connection :invalid-input :write-too-large)
                             :limit-bytes jsonl/frame-limit-bytes :observed-bytes (alength bytes)))))
    (locking lock
      (when (:closed? @state) (throw (ex-info "Connection closed" (:close-error @state))))
      (when admit! (admit!))
      (let [token (:next-write @state) written (promise)
            task {:token token :text (str text "\n") :written written}]
        (when-not (.offer ^ArrayBlockingQueue writes task)
          (throw (ex-info "JSON-line write queue is full" (error connection :capacity :write-overflow))))
        (swap! state (fn [s] (-> s (update :next-write inc')
                                (assoc-in [:pending-writes token] {:written written :attempted? false}))))
        (when commit! (commit!))
        written))))

(defn send!
  "Optional internal commit! runs after queue admission under the lock; it must not throw."
  ([connection native admit!] (enqueue! connection native admit! nil))
  ([connection native admit! commit!] (enqueue! connection native admit! commit!)))

(defn pending-written
  "Written promises of raw writes not yet recorded as sent. Read-only; each is
  delivered on flush or close."
  [{:keys [lock state]}]
  (locking lock (mapv :written (vals (:pending-writes @state)))))

(defn validate-message-consumer!
  "Pure current availability check; does not reserve a stream or validate delivery."
  [state consumer]
  (when (or (:closed? state) (not= :ready (:phase state)))
    (throw (ex-info "Connection is not ready" {:kind :invalid-input :reason :connection-not-ready})))
  (when (or (:owner consumer) (pos? (:pollers consumer)))
    (throw (ex-info "Connection message stream already in use" {:kind :busy :reason :message-consumer}))))

(defn server-request?
  "A frame a peer waits on an answer for: Codex JSON-RPC and Claude control requests."
  [frame]
  (contains? #{:request :control-request} (:type frame)))

(defn- idle-add!
  "Caller holds the lock. Keep a frame no turn owns. Server requests are all kept
  (up to idle-request-limit; one more closes the session). Held frames (the opening
  evidence a next turn must bind and de-duplicate with) keep the latest of each kind
  outside the ring buffer, so a flood never evicts them. Everything else goes to a
  bounded ring whose evictions are counted, never silent."
  [{:keys [idle hold? on-hold!] :as connection} frame]
  (let [kind (when hold? (hold? frame))
        _ (when (and kind on-hold!) (on-hold! kind frame))
        request? (server-request? frame)
        overflow? (and request? (>= (count (:requests @idle)) idle-request-limit))]
    (if overflow?
      (close! connection (error connection :capacity :idle-request-overflow))
      (swap! idle
             (fn [s]
               (let [s (update s :received inc)]
                 (cond
                   request? (-> s (update :requests conj frame) (update :requests-received inc))
                   kind (let [kept (filterv #(not= kind (first %)) (:held s))]
                          (cond-> (assoc s :held (conj kept [kind frame]))
                            (not= (count kept) (count (:held s))) (update :dropped inc)))
                   :else (let [q (conj (:frames s) frame) full? (> (count q) idle-frame-limit)]
                           (cond-> (assoc s :frames (if full? (pop q) q))
                             full? (update :dropped inc))))))))))

(defn- idle? [{:keys [idle consumer]}]
  (and (:enabled? @idle) (nil? (:owner @consumer)) (zero? (:pollers @consumer))))

(defn- drain-queue!
  "Caller holds the lock: move whatever the connection queue still holds to the idle buffer."
  [{:keys [messages] :as connection}]
  (loop [] (when-let [frame (.poll ^ArrayBlockingQueue messages)]
             (.incrementAndGet ^AtomicLong (:taken connection))
             (idle-add! connection frame) (recur))))

(defn enable-idle-drain!
  "Frames that arrive while no turn owns the connection go to a bounded idle
  buffer instead of filling the connection queue and closing the session."
  [{:keys [lock idle] :as connection}]
  (locking lock
    (swap! idle assoc :enabled? true)
    (when (idle? connection) (drain-queue! connection))))

(defn take-held!
  "Held opening evidence (the latest Claude init and result) that arrived while
  idle, in arrival order, once."
  [{:keys [lock idle]}]
  (locking lock
    (let [held (mapv second (:held @idle))]
      (swap! idle assoc :held [])
      held)))

(defn take-requests!
  "Server requests that arrived while idle, oldest first, once. The next turn
  observes them ahead of ordinary frames so it can answer them."
  [{:keys [lock idle]}]
  (locking lock
    (let [requests (vec (:requests @idle))]
      (swap! idle assoc :requests clojure.lang.PersistentQueue/EMPTY)
      requests)))

(defn return-requests!
  "Put requests taken by a turn that then failed to start back, ahead of newer ones."
  [{:keys [lock idle]} requests]
  (locking lock
    (swap! idle update :requests #(into (into clojure.lang.PersistentQueue/EMPTY requests) %))))

(defn idle-snapshot [{:keys [lock idle]}]
  (locking lock
    (let [s @idle]
      {:idle-frames (+ (count (:frames s)) (count (:requests s)) (count (:held s)))
       :idle-dropped (:dropped s) :idle-requests (:requests-received s)})))

(defn claim-messages! [{:keys [lock state consumer]} owner]
  (locking lock
    (validate-message-consumer! @state @consumer)
    (swap! consumer assoc :owner owner)))

(defn release-messages! [{:keys [lock consumer] :as connection} owner]
  (locking lock
    (when (identical? owner (:owner @consumer))
      (swap! consumer assoc :owner nil)
      (when (idle? connection) (drain-queue! connection)))))

(defn next-message!
  ([connection timeout-ms] (next-message! connection timeout-ms nil))
  ([{:keys [lock consumer messages taken]} timeout-ms owner]
   (locking lock
     (when-not (identical? owner (:owner @consumer))
       (throw (ex-info "Connection message stream already in use" {:kind :busy :reason :message-consumer})))
     (swap! consumer update :pollers inc))
   (try (let [frame (.poll ^ArrayBlockingQueue messages timeout-ms TimeUnit/MILLISECONDS)]
          (when frame (.incrementAndGet ^AtomicLong taken))
          frame)
        (finally (locking lock (swap! consumer update :pollers dec))))))

(defn queue-counts
  "Frames ever put on and taken from the connection queue: {:offered :taken}.
  offered minus taken is what the queue holds."
  [{:keys [offered taken]}]
  {:offered (.get ^AtomicLong offered) :taken (.get ^AtomicLong taken)})

(defn open!
  "Launch one explicitly selected binary/argv in cwd; raw internal transport only.
  :env, when given, names the only variables the child keeps from this process;
  :codex-home is a home to generate for it (see clajent.internal.hermetic), and
  :context-dir a directory of generated context files (a Claude prompt file);
  both are deleted once the child is gone. The settled state's :codex-home says
  what happened to the home: {:status :removed}, :restored (a replaced
  auth.json was copied back first), {:status :kept :path} when copying it back
  failed, or {:status :pending :path} when the child outlived termination."
  [{:keys [binary argv cwd env codex-home context-dir] :or {argv []}}
   {:keys [transport receive! message? on-close! initial-phase hold? on-hold!]
    :or {initial-phase :open}}]
  (when-not (and (string? binary) (not (str/blank? binary)) (not (str/includes? binary "\u0000"))
                 (vector? argv) (every? #(and (string? %) (not (str/includes? % "\u0000"))) argv)
                 (string? cwd) (.isAbsolute (io/file cwd)) (.isDirectory (io/file cwd)))
    (throw (ex-info "Explicit binary, argv and absolute existing cwd required" {:kind :invalid-input})))
  (let [remove-dir! #(try (some-> context-dir io/file hermetic/delete-tree!) (catch Throwable _ nil))
        home (try (some-> codex-home hermetic/codex-home!)
                  (catch Exception _
                    (remove-dir!)
                    (throw (ex-info "Cannot create the Codex home" (error {:transport transport} :executable :launch)))))
        release! #(let [outcome (when home
                                  (try {:status (if (hermetic/release-codex-home! home (:source codex-home))
                                                  :restored :removed)}
                                       (catch Throwable _ {:status :kept :path home})))]
                    (remove-dir!)
                    outcome)
        child (try (.start (cond-> (doto (ProcessBuilder. ^java.util.List (into [binary] argv))
                                     (.directory (io/file cwd)))
                             env (hermetic/environment! env home)))
                   (catch Exception _
                     (release!)
                     (throw (ex-info "Cannot launch stdio process" (error {:transport transport} :executable :launch)))))
        lock (Object.)
        state (atom {:connection-id (str (UUID/randomUUID))
                     :phase initial-phase :closed? false :close-error nil :pid (.pid child)
                     :alive? true :exit-code nil :stderr "" :next-write 0
                     :sent-count 0 :pending-writes {}})
        connection {:child child :transport transport :on-close! on-close! :lock lock :state state :done (promise)
                    :consumer (atom {:owner nil :pollers 0}) :hold? hold? :on-hold! on-hold!
                    :side-overflow (atom :fail)
                    :idle (atom {:enabled? false :frames clojure.lang.PersistentQueue/EMPTY
                                 :requests clojure.lang.PersistentQueue/EMPTY
                                 :held []
                                 :received 0 :requests-received 0 :dropped 0})
                    :writes (ArrayBlockingQueue. write-capacity) :messages (ArrayBlockingQueue. message-capacity)
                    :offered (AtomicLong.) :taken (AtomicLong.)}
        {:keys [writes messages]} connection
        stop-id (str "owned-" (:connection-id @state))
        out (process/daemon!
             "clajent-stdio-stdout"
             (fn []
               (try
                 (with-open [input (io/input-stream (.getInputStream child))]
                   (let [read! (jsonl/frame-reader input)]
                     (loop []
                       (when-not (:closed? @state)
                         (if-let [line (read!)]
                           (let [frame (receive! line)]
                             (when (message? frame)
                               (locking lock
                                 (when-not (:closed? @state)
                                   (if (idle? connection)
                                     (idle-add! connection frame)
                                     (if (.offer ^ArrayBlockingQueue messages frame)
                                       (.incrementAndGet ^AtomicLong (:offered connection))
                                       (close! connection (error connection :capacity :message-overflow)))))))
                             (recur))
                           (close! connection (error connection :transport :eof)))))))
                 (catch Throwable t (fail! connection t :stdout)))))
        err (process/daemon!
             "clajent-stdio-stderr"
             (fn []
               (try
                 (with-open [reader (io/reader (.getErrorStream child) :encoding "UTF-8")]
                   (let [buffer (char-array 4096)]
                     (loop []
                       (let [n (.read ^java.io.Reader reader buffer)]
                         (when (pos? n)
                           (locking lock
                             (when-not (= :closed (:phase @state))
                               (swap! state update :stderr
                                      (fn [old] (let [s (str old (String. buffer 0 n))]
                                                  (subs s (max 0 (- (count s) 16384))))))))
                           (recur))))))
                 (catch Throwable t (fail! connection t :stderr)))))
        writer (process/daemon!
                "clajent-stdio-writer"
                (fn []
                  (try
                    (with-open [output (io/writer (.getOutputStream child) :encoding "UTF-8")]
                      (loop []
                        (when-not (:closed? @state)
                          (when-let [{:keys [token text written]} (.poll ^ArrayBlockingQueue writes 25 TimeUnit/MILLISECONDS)]
                            (when (locking lock
                                    (when-not (:closed? @state)
                                      (swap! state assoc-in [:pending-writes token :attempted?] true)
                                      true))
                              (.write ^java.io.Writer output ^String text)
                              (.flush ^java.io.Writer output)
                              (locking lock
                                (when-not (:closed? @state)
                                  (swap! state (fn [s] (-> s (update :sent-count inc)
                                                          (update :pending-writes dissoc token))))
                                  (deliver written {:status :written :attempted? true})))))
                          (recur))))
                    (catch Throwable t (fail! connection t :stdin))))) ]
    ;; The JVM shutdown hook stops what is registered here. The stop closes the
    ;; connection (stdin, then SIGTERM, then SIGKILL via the supervisor, which
    ;; also releases the context dir and Codex home) and waits for that to finish.
    (process/register-stop! stop-id
                            (fn []
                              ;; Wait even when closing throws: the JVM must not exit
                              ;; before the child is terminated and the directories released.
                              (try (close! connection (error connection :cancelled :host-shutdown))
                                   (finally
                                     (deref (:done connection) (+ process/interrupt-grace-max-ms 5000) nil)))))
    (process/daemon!
     "clajent-stdio-supervisor"
     (fn []
       (let [failure (volatile! nil)]
         (try
           (loop [] (when-not (:closed? @state) (Thread/sleep 10) (recur)))
           (let [diagnostics (atom [])
                 ;; Closing a session is host termination, not a native interrupt: no SIGINT.
                 facts (try (process/terminate! child
                                               (fn [item] (swap! diagnostics #(vec (take-last 16 (conj % item)))))
                                               {:interrupt-grace-ms 0})
                            (catch Throwable _
                              (swap! diagnostics conj (error connection :transport :cleanup))
                              (try (.destroyForcibly (.toHandle child)) (.waitFor child 1000 TimeUnit/MILLISECONDS)
                                   (catch Throwable _))
                              {:termination (if (.isAlive child) :still-alive :forced)}))]
             (doseq [task [out err writer]] (deref task 100 nil))
             (let [home-outcome (if (.isAlive child)
                                  ;; A child that outlived termination may still write in its home.
                                  (do (process/daemon! "clajent-stdio-release" #(do (.waitFor child) (release!)))
                                      (when home {:status :pending :path home}))
                                  (release!))]
               (locking lock
                 (swap! state assoc :phase :closed :alive? (.isAlive child)
                        :exit-code (when-not (.isAlive child) (.exitValue child))
                        :termination facts :diagnostics @diagnostics)
                 (when home-outcome (swap! state assoc :codex-home home-outcome)))))
           (catch Throwable t (vreset! failure t))
           (finally
             ;; Whatever happened above, leave nothing registered and resolve :done.
             (try (process/unregister-stop! stop-id) (catch Throwable _))
             (deliver (:done connection)
                      (cond-> (dissoc @state :pending-writes)
                        @failure (assoc :error (error connection :transport :cleanup)))))))))
    connection))
