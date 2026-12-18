(ns clajent.internal.process
  "Minimal per-invocation process ownership. No shell, registry, or global executor."
  (:require [clajent.internal.descendants :as descendants]
            [clajent.internal.evidence :as evidence]
            [clajent.internal.request :as request]
            [clajent.internal.artifact :as artifact]
            [clajent.internal.codex-rollout :as codex-rollout]
            [clajent.internal.hermetic :as hermetic]
            [clajent.internal.jsonl :as jsonl]
            [clojure.java.io :as io])
  (:import (java.lang ProcessHandle)
           (java.nio.file Files Path)
           (java.nio.file.attribute FileAttribute)
           (java.util UUID)
           (java.util.concurrent ArrayBlockingQueue TimeUnit)))

(defn ^{:private false} daemon! [name f]
  (let [done (promise)
        thread (Thread. (fn []
                          (try (deliver done {:value (f)})
                               (catch Throwable t (deliver done {:exception t}))))
                        name)]
    (.setDaemon thread true)
    (.start thread)
    done))

(defn- watched-input
  "input, recording in waiting? (a volatile) whether a reader is inside a read
  of it. A reader waiting there has handled everything it read before; Linux
  does not wake such a read when another thread closes the pipe."
  ^java.io.InputStream [^java.io.InputStream input waiting?]
  (proxy [java.io.InputStream] []
    (read
      ([] (vreset! waiting? true)
          (try (.read input) (finally (vreset! waiting? false))))
      ([^bytes b] (vreset! waiting? true)
                  (try (.read input b) (finally (vreset! waiting? false))))
      ([^bytes b off len] (vreset! waiting? true)
                          (try (.read input b (int off) (int len)) (finally (vreset! waiting? false)))))
    (available [] (.available input))
    (close [] (.close input))))

(defn- message [^Throwable t]
  (or (.getMessage t) (.getName (class t))))

(defn- tail [s n]
  (if (> (count s) n) (subs s (- (count s) n)) s))

(def ^:private handle-marker (Object.))

(defn- handle-state! [handle]
  ;; Native promises already implement deref, timed deref, and realized? in both
  ;; JVM Clojure and Babashka. Metadata stays on each handle, without a registry.
  ;; Treat metadata/delivery as private; snapshot is the bounded printable view.
  (when-not (identical? handle-marker (::marker (meta handle)))
    (throw (ex-info "Expected a Clajent turn handle" {:kind :invalid-input})))
  (meta handle))

(defn snapshot [handle]
  (let [{::keys [state control lock begun last-event]} (handle-state! handle)]
    (locking lock
      (cond-> @state
        (not (:finished? @control))
        (assoc :elapsed-ms (quot (- (System/nanoTime) begun) 1000000))
        (not (:finished? @control))
        (assoc-in [:progress :last-event-ms] (quot (- (System/nanoTime) @last-event) 1000000))))))

(def event-log-limit
  "Most events a turn's log keeps; older ones are dropped and counted."
  256)

(defn events
  "Logged events with a :cursor above after, oldest first, and the log's
  accounting. :closed? is true once the turn accepts no more events."
  [handle after]
  (let [{::keys [control lock event-log]} (handle-state! handle)]
    (when-not (and (integer? after) (<= 0 after Long/MAX_VALUE))
      (throw (ex-info "Event cursor must be a nonnegative integer" {:kind :invalid-input})))
    (locking lock
      (let [{:keys [entries cursor dropped truncated]} @event-log]
        (when (> after cursor)
          (throw (ex-info "Event cursor is beyond the last logged event"
                          {:kind :invalid-input :cursor after :last-cursor cursor})))
        {:events (filterv #(> (:cursor %) after) entries)
         :next-cursor cursor
         :closed? (boolean (:evidence-closed? @control))
         :dropped dropped :truncated truncated
         :limit event-log-limit :string-limit evidence/retained-string-limit}))))

(defn cancel! [handle]
  (let [{::keys [state control lock process]} (handle-state! handle)]
    (locking lock
      ;; A child that already exited is finishing normally; do not relabel it.
      (if (or (:finished? @control) (:stop @control)
              (some-> ^Process @process (.isAlive) not))
        false
        (do (swap! control assoc :stop :cancelled)
            (swap! state assoc :status :stopping)
            (swap! state update :process assoc :stop-reason :cancelled)
            true)))))

(def interrupt-grace-ms 2000)
(def interrupt-grace-max-ms request/interrupt-grace-max-ms)
(def ^:private termination-grace-ms 500)
(def ^:private forced-wait-ms 1000)
(def ^:private observer-capacity 64)
(def ^:private observer-drain-ms 100)

(defn- descendants-of [^Process process]
  (try
    (with-open [children (.descendants (.toHandle process))]
      (reverse (vec (.toList children))))
    (catch Throwable _ nil)))

(def ^:private interrupt-supported?
  (not (.startsWith (str (System/getProperty "os.name")) "Windows")))

(defn- interrupt!
  "Java has no SIGINT API, so SIGINT is sent by running `kill -INT` on the pids.
  A nonzero exit only means some pid had already gone; launch failures are
  diagnostics. Returns whether the signal was requested."
  [pids diagnostic!]
  (when interrupt-supported?
    (try
      (let [kill (.start (doto (ProcessBuilder. ^java.util.List (into ["kill" "-INT"] (map str) pids))
                           (.redirectOutput java.lang.ProcessBuilder$Redirect/DISCARD)
                           (.redirectError java.lang.ProcessBuilder$Redirect/DISCARD)))]
        (when-not (.waitFor kill 1000 TimeUnit/MILLISECONDS)
          (.destroyForcibly kill)
          (diagnostic! {:kind :cleanup-error :message "kill -INT did not finish"}))
        true)
      (catch Throwable t
        (diagnostic! {:kind :cleanup-error :message (message t)})
        false))))

(defn- wait-gone! [^Process process handles ms]
  ;; Wait for the direct child and every known descendant, bounded by ms.
  (let [deadline (+ (System/nanoTime) (* ms 1000000))]
    (loop []
      (let [alive? (or (.isAlive process) (some #(.isAlive ^ProcessHandle %) handles))]
        (if (and alive? (< (System/nanoTime) deadline))
          (do (Thread/sleep 10) (recur))
          (not (.isAlive process)))))))

(defn- wait-after-interrupt! [^Process child grace-ms observe!]
  (if-not observe!
    (.waitFor child grace-ms TimeUnit/MILLISECONDS)
    (let [deadline (+ (System/nanoTime) (* grace-ms 1000000))]
      (loop []
        (observe! child)
        (let [remaining (- deadline (System/nanoTime))]
          (if (pos? remaining)
            (or (.waitFor child (min remaining 25000000) TimeUnit/NANOSECONDS) (recur))
            (not (.isAlive child))))))))

(defn ^{:private false} terminate!
  "Internal cleanup helper. Retain the one-argument call used by older loaded
  process workers when these shared helpers are refreshed in a persistent REPL.

  Sends SIGINT to the child and its visible descendants, waits up to
  :interrupt-grace-ms, lists descendants again, sends SIGTERM to what remains,
  waits briefly, then sends SIGKILL. An :interrupt-grace-ms of 0 skips SIGINT and
  starts with SIGTERM, which is how owned stdio sessions close. This is not
  process-group ownership."
  ([process] (terminate! process (fn [_] nil)))
  ([process diagnostic!] (terminate! process diagnostic! {}))
  ([^Process process diagnostic! {:keys [interrupt-grace-ms observe!] :or {interrupt-grace-ms interrupt-grace-ms}}]
    (if-not (.isAlive process)
      {:termination :already-exited}
      (let [signal! (fn [f target]
                      (try (f target)
                           (catch Throwable t
                             (diagnostic! {:kind :cleanup-error :message (message t)}))))
            _ (when observe! (observe! process))
            initial (descendants-of process)
            interrupted? (when (pos? interrupt-grace-ms)
                           (interrupt! (cons (.pid process) (map #(.pid ^ProcessHandle %) initial))
                                       diagnostic!))
            exited-on-interrupt? (and interrupted?
                                      (wait-after-interrupt! process interrupt-grace-ms observe!))
            ;; Descendants started during the grace are only visible while the child lives.
            later (when-not exited-on-interrupt? (descendants-of process))
            known (when (or initial later)
                    (vec (vals (into {} (map (fn [^ProcessHandle p] [(.pid p) p])) (concat initial later)))))]
        (doseq [^ProcessHandle child known]
          (when (.isAlive child)
            (signal! (fn [^ProcessHandle p] (.destroy p)) child)))
        (when-not exited-on-interrupt?
          ;; Process.destroy closes streams and can block behind a prompt write.
          ;; ProcessHandle only sends the signal, leaving escalation independent
          ;; of any thread holding a stream.
          (signal! (fn [^ProcessHandle p] (.destroy p)) (.toHandle process)))
        (let [exited? (wait-gone! process known termination-grace-ms)]
          (doseq [^ProcessHandle child known]
            (when (.isAlive child)
              (signal! (fn [^ProcessHandle p] (.destroyForcibly p)) child)))
          (when-not exited?
            (signal! (fn [^ProcessHandle p] (.destroyForcibly p)) (.toHandle process))
            (when-not (.waitFor process forced-wait-ms TimeUnit/MILLISECONDS)
              (diagnostic! {:kind :cleanup-error :message "Process did not exit after forced termination"})))
          ;; No stream is closed here: once the child is dead the readers see EOF
          ;; and a writer blocked on stdin gets a broken pipe. A descendant that
          ;; holds a pipe is handled by the drain-timeout path, which records its
          ;; own closes.
          {:termination (cond exited-on-interrupt? :exited-after-interrupt
                              exited? :exited-after-terminate
                              (.isAlive process) :still-alive
                              :else :forced)
           :interrupted? (boolean interrupted?)
           :interrupt-grace-ms (if interrupted? interrupt-grace-ms 0)
           :grace-ms termination-grace-ms
           :descendants-observed (when known (count known))})))))

;; One JVM shutdown hook stops every live handle. Installed on first start!,
;; never on require. Entries are removed when their handle finishes.
(defonce ^:private live-stops (atom {}))

(def ^:private stdin-failure-wait-ms
  "Most a failed prompt write waits for the child's stdout to show its own error."
  1000)

(def ^:private stdin-failure-exit-ms
  "Most a superseded stdin failure waits for the child to exit by itself before
  it is stopped."
  500)

(def ^:private cleanup-wait-ms
  "Most a handle's stop waits, after the child is stopped, for its worker's cleanup."
  3000)

(defn ^{:private false} stop-live!
  "Shutdown hook body: run each live handle's stop sequence concurrently and wait.
  A turn's stop includes a bounded wait for its artifact and Codex home cleanup."
  []
  (let [running (mapv (fn [stop] (daemon! "clajent-shutdown-stop" stop)) (vals @live-stops))]
    (doseq [done running] (deref done (+ interrupt-grace-max-ms 5000 cleanup-wait-ms) nil))))

(defonce ^:private shutdown-hook
  (delay (.addShutdownHook (Runtime/getRuntime)
                           (Thread. ^Runnable (fn [] (stop-live!)) "clajent-shutdown"))
         true))

(defn register-stop!
  "Register stop (a no-argument fn that returns once its child is stopped) under
  id with the shutdown hook, installing the hook if needed."
  [id stop]
  (force shutdown-hook)
  (swap! live-stops assoc id stop)
  nil)

(defn unregister-stop! [id] (swap! live-stops dissoc id) nil)

(defn- artifacts! [plan]
  (when (seq (:artifacts plan))
    (let [dir (Files/createTempDirectory "clajent-" (make-array FileAttribute 0))]
      (try
        {:dir dir
         :files (into {}
                      (for [{:keys [id placeholder content file]} (:artifacts plan)
                            :let [path (.resolve dir ^String (or file (str (name id) ".json")))]]
                        (do (when (some? content) (spit (.toFile path) content :encoding "UTF-8"))
                            [placeholder path])))}
        (catch Throwable t
          (doseq [f (reverse (file-seq (.toFile dir)))] (.delete ^java.io.File f))
          (throw t))))))

(defn- clean! [artifacts]
  (when-let [^Path dir (:dir artifacts)]
    ;; Delete only owned paths, never recursively follow a provider-created link.
    (doseq [^Path path (vals (:files artifacts))]
      (Files/deleteIfExists path))
    (Files/deleteIfExists dir)))

(defn- replace-environment! [^ProcessBuilder builder values]
  (doto (.environment builder) (.clear) (.putAll values))
  builder)

(defn- child-environment
  "The environment the child got, when it differs from this process's: a
  prepared turn's :child-env, with any :extra-env on top; nil otherwise."
  [options]
  (let [{:keys [child-env extra-env]} options]
    (cond
      (seq extra-env) (merge (or child-env (into {} (System/getenv))) extra-env)
      :else child-env)))

(defn- rollout-home [plan child-env]
  (cond
    (:codex-home plan) (get-in plan [:codex-home :source])
    (nil? child-env) (hermetic/codex-source-home (System/getenv))
    :else
    (when-let [home (or (some-> (not-empty (get child-env "CODEX_HOME")) io/file)
                        (some-> (not-empty (get child-env "HOME")) (io/file ".codex")))]
      (str (if (.isAbsolute ^java.io.File home) home (io/file (:cwd plan) home))))))

(defn- codex-turn-error
  "For a Codex turn that failed (turn.failed, an error event, or a nonzero
  exit), the error its session rollout recorded (see
  clajent.internal.codex-rollout), read from the user's Codex home, which a
  hermetic turn's generated home links sessions/ to; else nil."
  [provider plan child-env evidence exit-code started-ms]
  (when (and (= :codex provider)
             (:session-id evidence)
             (or (= "turn.failed" (get-in evidence [:terminal "type"]))
                 (:native-error evidence)
                 (and (integer? exit-code) (not (zero? exit-code)))))
    (codex-rollout/turn-error (rollout-home plan child-env)
                              (:session-id evidence) started-ms)))

(defn- codex-context
  "For a Codex turn with a native session, the conversation's size its
  session rollout recorded (see clajent.internal.codex-rollout); else nil."
  [provider plan child-env evidence started-ms]
  (when (and (= :codex provider) (:session-id evidence))
    (codex-rollout/context (rollout-home plan child-env)
                           (:session-id evidence) started-ms)))

(defn start! [request options plan]
  (let [run-id (str (UUID/randomUUID))
        provider (:provider request)
        started-ms (System/currentTimeMillis)
        begun (System/nanoTime)
        elapsed #(quot (- (System/nanoTime) begun) 1000000)
        last-event (atom begun)
        completion (promise)
        state (atom {:run-id run-id :provider provider :status :starting :session nil
                     :process {:pid nil :phase :not-started :alive? false}
                     :progress {:event-count 0 :last-event-ms 0 :callback-error-count 0}})
        control (atom {:finished? false :stop nil})
        lock (Object.)
        process (atom nil)
        tracking (when (:track-descendants? options) (descendants/tracker))
        observe! (when tracking
                   (fn [child]
                     (let [n (descendants/observe! tracking child)]
                       (when (not= n (get-in @state [:process :descendants-observed]))
                         (swap! state assoc-in [:process :descendants-observed] n)))))
        ;; The last event-log-limit accepted events, so a turn can be read
        ;; without a callback. Appended under lock with evidence acceptance.
        event-log (atom {:entries clojure.lang.PersistentQueue/EMPTY
                         :cursor 0 :dropped 0 :truncated 0})
        turn (with-meta completion {::marker handle-marker ::state state
                                    ::control control ::lock lock ::begun begun
                                    ::process process ::event-log event-log ::last-event last-event})
        collected (atom (evidence/initial options))
        diagnostic (atom [])
        failure (atom nil)
        closed-streams (atom #{})
        ;; Whether each stream's reader is waiting inside a read (see watched-input).
        waiting {:stdout (volatile! false) :stderr (volatile! false)}
        stderr (atom "")
        exit-code (atom nil)
        last-message (atom nil)
        artifacts (atom nil)
        cleanup-done (promise)
        stdout-done (promise)
        codex-home (atom nil)
        callback (:on-event options)
        excluded-ms (atom 0)
        observer-queue (when callback (ArrayBlockingQueue. observer-capacity))
        _ (when callback
            (swap! state assoc :observer
                   {:capacity observer-capacity :closed? false :in-flight? false
                    :enqueued-count 0 :started-count 0 :completed-count 0
                    :overflow-count 0 :discarded-count 0}))
        diagnostic! (fn [data] (swap! diagnostic #(vec (take-last 16 (conj % data)))))
        settlement (when tracking
                     (delay
                       (let [child @process
                             exited-at (when (and child (not (.isAlive ^Process child))) (elapsed))
                             cleanup (if child
                                       (try (descendants/settle! tracking child)
                                            (catch Exception e
                                              (diagnostic! {:kind :cleanup-error :message (message e)})
                                              {:confirmed false :reason "Descendant inspection failed."
                                               :observed (get-in @state [:process :descendants-observed] 0)
                                               :surviving-pids []}))
                                       {:confirmed true :observed 0 :surviving-pids []})]
                         (when exited-at (swap! excluded-ms + (- (elapsed) exited-at)))
                         (swap! state update :process assoc :cleanup cleanup
                                :descendants-observed (:observed cleanup)))))
        log! (fn [[event cut?]]
               (swap! event-log
                      (fn [{:keys [entries cursor] :as log}]
                        (let [cursor (inc cursor)
                              entries (conj entries (assoc event :cursor cursor))
                              over? (> (count entries) event-log-limit)]
                          (cond-> (assoc log :cursor cursor :entries (if over? (pop entries) entries))
                            over? (update :dropped inc)
                            cut? (update :truncated inc))))))
        stopped? (atom false)
        ;; Set by the host's stop, so draining ends at once instead of using up the
        ;; time the shutdown hook gives cleanup.
        shutting-down? (atom false)
        stop-done (promise)
        stop-child! (fn [^Process child]
                      (if (compare-and-set! stopped? false true)
                        (try
                          (swap! state update :process assoc :phase :stopping
                                 :stop-reason (or (get-in @state [:process :stop-reason])
                                                  (:stop @control)))
                          (let [facts (terminate! child diagnostic!
                                                  {:observe! observe!
                                                   :interrupt-grace-ms (get options :interrupt-grace-ms
                                                                            interrupt-grace-ms)})]
                            (swap! state update :process merge facts
                                   {:alive? (.isAlive child)}))
                          (finally (deliver stop-done true)))
                        ;; A concurrent caller (the shutdown hook) waits for the stop in progress.
                        (deref stop-done (+ interrupt-grace-max-ms 5000) nil)))
        host-stop! (fn []
                     (reset! shutting-down? true)
                     (locking lock
                       ;; A child that already exited is finishing normally; do not relabel it.
                       (when-not (or (:finished? @control) (:stop @control)
                                     (some-> ^Process @process (.isAlive) not))
                         (swap! control assoc :stop :cancelled)
                         (swap! state assoc :status :stopping)
                         (swap! state update :process assoc :stop-reason :host-shutdown)))
                     (when-let [child @process] (stop-child! child))
                     ;; The worker's finally removes the artifacts and Codex home; a daemon
                     ;; thread would die with the JVM, so wait for it, bounded.
                     (deref cleanup-done cleanup-wait-ms nil))
        emit! (fn [event]
                (when callback
                  (locking lock
                    (when-not (or (:finished? @control) @failure
                                  (get-in @state [:observer :closed?]))
                      (if (.offer observer-queue (assoc event :run-id run-id :provider provider))
                        (swap! state update-in [:observer :enqueued-count] inc)
                        (swap! state update-in [:observer :overflow-count] inc))))))
        close-observer! (fn []
                          (when callback
                            (locking lock
                              (when-not (get-in @state [:observer :closed?])
                                (.clear observer-queue)
                                (swap! state update :observer
                                       (fn [facts]
                                         (assoc facts :closed? true
                                                :discarded-count (- (:enqueued-count facts)
                                                                    (:started-count facts)))))))))
        fail! (fn [error]
                (locking lock
                  (when (and (not (:finished? @control))
                             (compare-and-set! failure nil error))
                    (when-not (:stop @control)
                      (swap! control assoc :stop :failed)
                      (swap! state assoc :status :stopping)
                      (swap! state update :process assoc :stop-reason :failed)))))
        own-close? (fn [label ^Throwable t]
                     (and (contains? @closed-streams label)
                          (instance? java.io.IOException t)))
        provider-error-seen? #(let [t (:terminal @collected)]
                                (or (true? (get t "is_error")) (= "turn.failed" (get t "type"))))
        ;; A child that fails early may close stdin before reading the prompt. Keep
        ;; reading its stdout (until EOF, or a bounded wait) so its own terminal
        ;; error is reported rather than the pipe error.
        stdin-failure-superseded? (fn []
                                    (let [limit (+ (System/nanoTime) (* stdin-failure-wait-ms 1000000))]
                                      (loop []
                                        (cond (provider-error-seen?) true
                                              (realized? stdout-done) (provider-error-seen?)
                                              (> (System/nanoTime) limit) false
                                              :else (do (Thread/sleep 5) (recur))))))
        stream! (fn [label f]
                  (daemon! (str "clajent-" (name label) "-" run-id)
                           (fn []
                             (try (f)
                                  (catch Throwable t
                                    ;; Only the IOException raised by our own close at drain
                                    ;; timeout is expected; any other failure still counts.
                                    (when (and (= :stdin label) (not (own-close? label t))
                                               (stdin-failure-superseded?))
                                      (swap! closed-streams conj label)
                                      ;; The provider's error is reported, but a child that
                                      ;; stays alive must still be stopped, or a turn with
                                      ;; no timeout would wait for it forever.
                                      (when-let [^Process child @process]
                                        (when-not (.waitFor child stdin-failure-exit-ms TimeUnit/MILLISECONDS)
                                          (stop-child! child))))
                                    (when-not (own-close? label t)
                                      (fail! (merge (if (= :output-limit (:kind (ex-data t)))
                                                      (ex-data t) {:kind :transport})
                                                    {:stream label :message (message t)})))
                                    (throw t))))))
        deadline! (fn []
                    (when (or (:timeout-ms request) (:idle-timeout-ms request))
                      (locking lock
                        (let [reason (cond
                                       (and (:timeout-ms request)
                                            (>= (- (elapsed) @excluded-ms) (:timeout-ms request)))
                                       :timeout
                                       ;; Never overwrite a finished turn: only a launched, live
                                       ;; child that has not produced a terminal event can be idle.
                                       (and (:idle-timeout-ms request)
                                            (not (:evidence-closed? @control))
                                            (not (:terminal @collected))
                                            (some-> ^Process @process (.isAlive))
                                            (>= (quot (- (System/nanoTime) @last-event) 1000000)
                                                (:idle-timeout-ms request)))
                                       :idle-timeout)]
                          (when (and reason (not (:stop @control)))
                            (swap! control assoc :stop :timed-out :timeout-kind reason)
                            (swap! state assoc :status :stopping)
                            (swap! state update :process assoc :stop-reason :timed-out))))))]
    (when callback
      (daemon!
       (str "clajent-observer-" run-id)
       (fn []
         (loop []
           (when-not (get-in @state [:observer :closed?])
             (when-let [event (.poll observer-queue 25 TimeUnit/MILLISECONDS)]
               ;; Admission shares the finalization gate. An admitted callback
               ;; runs outside it and may enter/return after closure.
               (when (locking lock
                       (when-not (or @failure (get-in @state [:observer :closed?]))
                         (swap! state update :observer
                                (fn [facts] (-> facts (assoc :in-flight? true)
                                                (update :started-count inc))))
                         true))
                 (try (callback event)
                      (catch Throwable t
                        (locking lock
                          (when-not (get-in @state [:observer :closed?])
                            (diagnostic! {:kind :callback-error :message (message t)})
                            (swap! state update-in [:progress :callback-error-count] inc))))
                      (finally
                        (locking lock
                          (when-not (get-in @state [:observer :closed?])
                            (swap! state update :observer
                                   (fn [facts] (-> facts (assoc :in-flight? false)
                                                   (update :completed-count inc))))))))))
             (recur))))))
    ;; Registered before anything is prepared, so a shutdown during preparation
    ;; stops the turn (no child is launched) and waits for its cleanup.
    (force shutdown-hook)
    (swap! live-stops assoc run-id host-stop!)
    (daemon!
     (str "clajent-" run-id)
     (fn []
       (try
         (reset! artifacts (artifacts! plan))
         (reset! codex-home (some-> (:codex-home plan) hermetic/codex-home!))
         (deadline!)
         (when-not (or (:stop @control) @shutting-down?)
           (let [template (:argv plan)
                 ;; A caller may use placeholder text literally in another operand.
                 paths (into {} (for [{:keys [id placeholder]} (:artifacts plan)]
                                  [[(get request/artifact-flags id) placeholder]
                                   (str (get (:files @artifacts) placeholder))]))
                 argv (mapv (fn [i arg] (get paths [(get template (dec i)) arg] arg))
                            (range) template)
                 builder (doto (ProcessBuilder. ^java.util.List (into [(:executable plan)] argv))
                           (.directory (io/file (:cwd plan))))
                 _ (cond
                     (:child-env options) (replace-environment! builder (:child-env options))
                     (:env plan) (hermetic/environment! builder (:env plan) @codex-home))
                 _ (when-let [extra (not-empty (:extra-env options))]
                     (.putAll (.environment builder) ^java.util.Map extra))
                 child (.start builder)]
             (reset! process child)
             (when observe! (observe! child))
             ;; The idle clock starts at launch, not while artifacts are prepared.
             (reset! last-event (System/nanoTime))
             (locking lock
               (swap! state assoc :status (if (:stop @control) :stopping :running))
               (swap! state update :process assoc :pid (.pid child) :phase :running :alive? true))
             ;; Drains begin before stdin is written. Each is isolated from the supervisor.
             (let [out (stream!
                        :stdout
                        #(try
                           (with-open [input (io/input-stream (watched-input (.getInputStream child) (:stdout waiting)))]
                           (let [read-frame! (jsonl/frame-reader input (or (:frame-limit-bytes options) jsonl/frame-limit-bytes))]
                             (loop []
                               (when-not @failure
                                 (when-let [line (read-frame!)]
                                   (try
                                     (let [native (evidence/parse-line provider line)
                                           event (evidence/event provider native)
                                           logged (evidence/bound-strings
                                                   (assoc event :run-id run-id :provider provider))
                                           accepted? (locking lock
                                                       (when-not (or @failure (:finished? @control)
                                                                     (:evidence-closed? @control))
                                                         (let [observed (swap! collected (fn [old] (evidence/observe provider old native)))]
                                                           (if-let [error (:protocol-error observed)]
                                                             (do (fail! (assoc error :stream :stdout)) false)
                                                             (do
                                                               (reset! last-event (System/nanoTime))
                                                               (swap! state
                                                                      (fn [s]
                                                                        (-> s
                                                                            (assoc :session (when-let [id (:session-id observed)]
                                                                                              {:provider provider :id id}))
                                                                            (assoc-in [:progress :event-count] (:event-count observed))
                                                                            (assoc-in [:progress :last-event] (:type event))
                                                                            (assoc-in [:progress :text-preview]
                                                                                      (tail (or (:partial-text observed) "") 240)))))
                                                               (log! logged)
                                                               true)))))]
                                       (when accepted? (emit! event)))
                                     (catch Throwable t
                                       (fail! {:kind :protocol :stream :stdout :message (message t)
                                               :invalid-line (tail line 2048)})
                                       (throw t)))
                                   (when-not @failure (recur)))))))
                           (finally (deliver stdout-done true))))
                   err (stream!
                        :stderr
                        #(with-open [reader (io/reader (watched-input (.getErrorStream child) (:stderr waiting))
                                                   :encoding "UTF-8")]
                           (let [buffer (char-array 4096)]
                             (loop []
                               (let [n (.read ^java.io.Reader reader buffer)]
                                 (when (pos? n)
                                   (swap! stderr (fn [s] (tail (str s (String. buffer 0 n)) 16384)))
                                   (recur)))))))
                   in (stream!
                       :stdin
                       #(with-open [writer (io/writer (.getOutputStream child) :encoding "UTF-8")]
                          (.write ^java.io.Writer writer ^String (:stdin plan))))]
               (loop []
                 (deadline!)
                 (when observe! (observe! child))
                 (if (:stop @control)
                   (stop-child! child)
                   (when-not (.waitFor child 25 TimeUnit/MILLISECONDS) (recur))))
               (when-not (.isAlive child) (reset! exit-code (.exitValue child)))
               (swap! state update :process assoc :phase :draining :alive? (.isAlive child)
                      :exit-code @exit-code)
               ;; Release pipes inherited by known descendants before waiting for EOF.
               (when settlement
                 (deadline!)
                 (force settlement))
               (doseq [[label task] [[:stdout out] [:stderr err] [:stdin in]]]
                 (let [drain-begun (elapsed)
                       result (loop []
                                (deadline!)
                                (let [result (deref task 25 ::pending)]
                                  (if (and (= ::pending result)
                                           (not (:stop @control)) (not @shutting-down?)
                                           (< (- (elapsed) drain-begun) 1500))
                                    (recur)
                                    result)))]
                   (cond
                     (and (= ::pending result) (:terminal @collected) (= 0 @exit-code))
                     ;; A descendant holding the stream open outlived a finished turn:
                     ;; close our end and report it, rather than fail the result.
                     ;; Closed on its own thread: closing stdin flushes, which blocks while
                     ;; a descendant holds stdin unread; the bounded wait below still runs.
                     ;; Any IOException from this stream after the close is taken as caused
                     ;; by it (see own-close?).
                     (do (swap! closed-streams conj label)
                         (daemon! (str "clajent-close-" (name label) "-" run-id)
                                  (fn []
                                    (try (case label
                                           :stdout (.close (.getInputStream child))
                                           :stderr (.close (.getErrorStream child))
                                           :stdin (.close (.getOutputStream child)))
                                         (catch Throwable t (diagnostic! {:kind :cleanup-error :message (message t)})))))
                         (diagnostic! {:kind :drain-timeout :stream label})
                         ;; The reader must finish the events it already read before the
                         ;; result is projected; otherwise the result may be incomplete.
                         (let [closed-begun (elapsed)
                               settled (loop []
                                         (deadline!)
                                         (let [r (deref task 25 ::pending)]
                                           (if (and (= ::pending r)
                                                    (not (:stop @control)) (not @shutting-down?)
                                                    (< (- (elapsed) closed-begun) 1500))
                                             (recur)
                                             r)))]
                           (cond
                             ;; The host's stop cut the wait short, not a stuck reader: the
                             ;; accepted result stands, and cleanup still completes.
                             (and (= ::pending settled) @shutting-down?)
                             (stop-child! child)
                             ;; The reader still waits inside a read after our close: Linux
                             ;; does not wake it, but it has handled every frame it read, so
                             ;; the finished turn stands and the reader is left to end when
                             ;; the descendant lets go of the pipe.
                             (and (= ::pending settled) (some-> (get waiting label) deref))
                             (diagnostic! {:kind :reader-left-waiting :stream label})
                             (= ::pending settled)
                             (do (stop-child! child)
                                 (fail! {:kind :transport
                                         :message (str "Timed out draining " (name label))}))
                             (and (:exception settled)
                                  (not (own-close? label (:exception settled))))
                             (fail! {:kind :transport :message (message (:exception settled))}))))
                     (= ::pending result)
                     (do (stop-child! child)
                         (fail! {:kind :transport :message (str "Timed out draining " (name label))}))
                     (and (:exception result) (not (own-close? label (:exception result))))
                     (fail! {:kind :transport :message (message (:exception result))}))))
               (when-let [path (get (:files @artifacts) "{clajent:last-message}")]
                 (reset! last-message (artifact/read-last-message! path))))))
         (catch Throwable t
           (fail! (merge (if (#{:output-limit :transport} (:kind (ex-data t)))
                           (ex-data t) {:kind (if @process :transport :executable)})
                         {:message (message t)}))
           (when-let [child @process]
             (stop-child! child)
             (when-not (.isAlive ^Process child) (reset! exit-code (.exitValue ^Process child)))))
         (finally
           (when settlement (force settlement))
           (try (clean! @artifacts)
                (catch Throwable t (diagnostic! {:kind :cleanup-error :message (message t)})))
           (when-let [home @codex-home]
             (let [source (get-in plan [:codex-home :source])
                   ^Process child @process]
               (if (and child (.isAlive child))
                 ;; A child that outlived termination may still write in its home.
                 ;; The result is delivered first, so it names the home instead.
                 (do (diagnostic! {:kind :codex-home-pending :codex-home home
                                   :message "The child outlived termination; its Codex home is released when it exits"})
                     (daemon! (str "clajent-codex-home-" run-id)
                              #(do (.waitFor child) (hermetic/release-codex-home! home source))))
                 (try (when (hermetic/release-codex-home! home source)
                        (diagnostic! {:kind :codex-auth-restored
                                      :message "Codex replaced the linked auth.json; it was copied back to the Codex home"}))
                      (catch Throwable t
                        (diagnostic! {:kind :cleanup-error :message (message t) :codex-home home}))))))
           (deliver cleanup-done true)))
       (locking lock
         (deadline!)
         (swap! control assoc :evidence-closed? true))
       ;; Observation is optional: give quick callbacks a bounded chance, never
       ;; turn backlog or a blocked callback into an execution failure/deadline.
       (when callback
         (let [drain-begun (elapsed)]
           (loop []
             (let [facts (:observer @state)]
               (when (and (not (:stop @control))
                          (or (:in-flight? facts)
                              (< (:started-count facts) (:enqueued-count facts)))
                          (< (- (elapsed) drain-begun) observer-drain-ms)
                          (or (nil? (:timeout-ms request))
                              (< (- (elapsed) @excluded-ms) (:timeout-ms request))))
                 (Thread/sleep 5)
                 (recur))))
           (close-observer!)
           (swap! excluded-ms + (- (elapsed) drain-begun))))
       (let [projection (try
                          (evidence/project provider @collected
                                            {:request request :exit-code @exit-code
                                             :last-message @last-message :stderr @stderr
                                             :turn-error (codex-turn-error provider plan (child-environment options) @collected @exit-code started-ms)
                                             :rollout-context (codex-context provider plan (child-environment options) @collected started-ms)})
                          (catch Throwable t
                            {:status :failed :text (or (:partial-text @collected) "")
                             :session (when-let [id (:session-id @collected)] {:provider provider :id id})
                             :usage nil :context-size nil :cost-usd nil
                             :schema-validation (if (contains? request :output-schema) :not-performed :not-requested)
                             :error {:kind :protocol :message (message t)}
                             :native (merge {:terminal (:terminal @collected) :exit-code @exit-code
                                             :stderr @stderr}
                                            (evidence/retention @collected))}))]
         (locking lock
           (deadline!)
           (when-let [^Process child @process]
             (swap! state update :process assoc :alive? (.isAlive child)
                    :phase (if (.isAlive child) :stop-failed :exited) :exit-code @exit-code))
           (let [stop (:stop @control)
                 error (case stop
                         :cancelled {:kind :cancelled :message "Invocation cancelled"}
                         :timed-out (if (= :idle-timeout (:timeout-kind @control))
                                      {:kind :idle-timeout :message "Invocation idle timeout exceeded"}
                                      {:kind :timeout :message "Invocation deadline exceeded"})
                         @failure)
                 result (cond-> (assoc projection :run-id run-id :provider provider :duration-ms (elapsed))
                          (:context plan) (assoc :context (:context plan))
                          error (assoc :status (or stop :failed) :error error)
                          @failure (assoc-in [:native :process-error] @failure)
                          callback (assoc-in [:native :observer] (:observer @state))
                          true (assoc-in [:native :process] (:process @state))
                          true (assoc-in [:native :diagnostics] @diagnostic))]
             (swap! state assoc-in [:progress :last-event-ms]
                    (quot (- (System/nanoTime) @last-event) 1000000))
             (swap! control assoc :finished? true)
             (swap! live-stops dissoc run-id)
             (swap! state assoc :status (:status result) :session (:session result)
                    :duration-ms (:duration-ms result)
                    :elapsed-ms (:duration-ms result)
                    :error (when-let [error (:error result)]
                             (-> (select-keys error [:kind :provider-exit-code])
                                 (assoc :message (tail (or (:message error) "") 512)))))
             (deliver completion result))))))
    turn))
