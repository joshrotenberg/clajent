(ns clajent.client
  "Client layer over the kernel RPC, for apps and scripts.

   A client keeps a replica of the kernel's view: it folds the event stream
   with clajent.protocol.model/apply-event (the kernel's own fold), skips events it has
   already seen, and after a disconnect reconnects and resumes with :since, so
   the replica stays equal to the kernel's view at the replica's :seq.

   On top of that:
     call, create!, prompt!, approve!, ...   ops as functions; errors throw
                                             ex-info carrying the kernel's :code
     await-turn, await-session               wait for what events report
     watch!                                  run a fn on every applied event
     scope, open!, turn!, exec               scripted workflows: a scope owns
                                             the sessions it opens and closes
                                             them, turn! answers approvals with
                                             a callback (deny unless told
                                             otherwise), exec runs a verifier"
  (:require
   [clajent.client.conn :as conn]
   [clajent.protocol.tasks]
   [clajent.protocol.model :as model]
   [clajent.protocol.paths :as paths]
   [babashka.process :as p])
  (:import
   (java.util.concurrent TimeUnit)))

;; ---------------------------------------------------------------------------
;; Connection and replica
;; ---------------------------------------------------------------------------

(def ^:private result-cache-limit 512)

(defn- notify! [client e]
  (doseq [[_ f] @(:watchers client)]
    (try (f e @(:state client)) (catch Throwable _ nil))))

(defn- record-turn! [client {:keys [result] turn-id :turn/id session-id :session/id}]
  (when turn-id
    (let [r (assoc result :turn/id turn-id :session/id session-id)]
      (swap! (:turns client) (fn [m] (let [m (assoc m turn-id r)]
                                       (if (> (count m) result-cache-limit) (dissoc m (first (keys m))) m))))
      (doseq [w (get @(:waiters client) turn-id)] (deliver w r))
      (swap! (:waiters client) dissoc turn-id))))

(defn- resolve-port
  "An explicit :port, else the daemon's port file in the state dir, else the
   default. Read on every connect: a restarted daemon may have a new port."
  [{:keys [port state-dir]}]
  (or port
      (:port (paths/read-port-file (paths/state-dir state-dir)))
      paths/default-port))

(defn- socket-transport [{:keys [host codec] :as opts}]
  (let [port (resolve-port opts)
        c (conn/connect :host host :port port :codec codec)]
    {:request (fn [op params] (conn/request c op params))
     :next-event (fn [] (conn/next-event c))
     :close (fn [] (conn/close c))
     :label (str "rpc " (name codec) " @ " host ":" port)}))

(defn- open-transport [opts]
  (if (= :local (:kernel opts))
    ;; resolved at runtime so RPC-only apps never load the kernel or clajent
    (let [transport (try (requiring-resolve 'clajent.kernel.local/transport)
                         (catch java.io.FileNotFoundException _ nil))]
      (when-not transport
        (throw (ex-info "an embedded kernel needs kernel/src on the classpath" {:code :unsupported})))
      (transport opts))
    (socket-transport opts)))

(defn- refresh-ops! [client t]
  (future (try (swap! (:state client) assoc :ops ((:request t) :ops/list nil)) (catch Exception _ nil))))

(defn- apply! [client c e]
  (let [{:keys [seq]} @(:state client)
        snapshot? (= :kernel/snapshot (:event e))]
    (when (or snapshot? (> (:seq e 0) seq))
      (swap! (:state client) #(-> % (update :view model/apply-event e) (assoc :seq (:seq e))))
      (case (:event e)
        :session/turn-completed (record-turn! client e)
        :registry/changed (refresh-ops! client c)
        nil)
      (notify! client e))))

(defn- run-loop! [client]
  (future
    (while @(:running client)
      (try
        (let [t (open-transport (:opts client))
              since (let [s (:seq @(:state client))] (when (pos? s) s))
              ops ((:request t) :ops/list nil)
              sub ((:request t) :events/subscribe {:since since})]
          (reset! (:conn client) t)
          (swap! (:state client) assoc :status :live :ops ops :label (:label t))
          (notify! client {:event :client/connected :resumed? (:resumed? sub) :since since})
          (loop []
            (let [e ((:next-event t))]
                (if (= :disconnected (:event e))
                  (do (reset! (:conn client) nil)
                      (swap! (:state client) assoc :status :down)
                      (notify! client {:event :client/disconnected}))
                  (do (apply! client t e) (recur))))))
          (catch Exception e
            (when (not= :down (:status @(:state client)))
              (swap! (:state client) assoc :status :down)
              (notify! client {:event :client/disconnected :message (ex-message e)}))))
      (when @(:running client) (Thread/sleep 2000)))))

(defn connect
  "Start a client. It connects in the background and keeps reconnecting until
   disconnect.
     RPC:      :host (127.0.0.1) :port :codec (:edn or :transit). Without
               :port, the daemon's port file in :state-dir (default
               $CLAJENT_KERNEL_HOME or ~/.local/state/clajent/kernel), else 7980.
               clajent.client.daemon/ensure! starts a daemon when none runs.
     embedded: :kernel :local, plus optional :journal and :ext for the kernel
   The API is the same either way."
  [& {:keys [host codec] :or {host "127.0.0.1" codec :edn} :as opts}]
  (let [client {:opts (merge opts {:host host :codec codec})
                :conn (atom nil)
                :state (atom {:seq 0 :view {:sessions {}} :status :connecting :ops []})
                :watchers (atom {})
                :turns (atom (array-map))
                :waiters (atom {})
                :running (atom true)}]
    (assoc client :loop (run-loop! client))))

(defn disconnect [client]
  (reset! (:running client) false)
  (some-> @(:conn client) :close (apply [])))

(defn state [client] @(:state client))
(defn status [client] (:status @(:state client)))
(defn view [client] (:view @(:state client)))
(defn sessions [client] (vals (:sessions (view client))))
(defn session [client id] (get-in (view client) [:sessions id]))
(defn ops [client] (:ops @(:state client)))

(defn watch!
  "Call (f event state) after each applied event, plus :client/connected and
   :client/disconnected. Runs on the client's reader thread: keep it short."
  [client k f]
  (swap! (:watchers client) assoc k f)
  k)

(defn unwatch! [client k] (swap! (:watchers client) dissoc k))

(defn await-live
  "Block until connected, up to timeout-ms. Returns true when live."
  [client timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (cond (= :live (status client)) true
            (> (System/currentTimeMillis) deadline) false
            :else (do (Thread/sleep 20) (recur))))))

;; ---------------------------------------------------------------------------
;; Ops
;; ---------------------------------------------------------------------------

(defn call
  "Send one op. Returns its result; a kernel error throws ex-info whose data
   has the :code, e.g. :not-found, :busy, :vetoed, :invalid-params."
  [client op & [params]]
  (let [t (or @(:conn client)
              (throw (ex-info "not connected to the kernel" {:code :not-connected})))]
    (try ((:request t) op params)
         (catch clojure.lang.ExceptionInfo e
           (let [err (:error (ex-data e))]
             (throw (ex-info (ex-message e) (merge {:code :failed} err) e)))))))

(defn create! [client params] (call client :session/create params))
(defn prompt!
  "Start a turn. With :timeout-ms the kernel interrupts it if it runs longer."
  [client id text & {:keys [timeout-ms]}]
  (call client :session/prompt (cond-> {:session/id id :prompt text} timeout-ms (assoc :timeout-ms timeout-ms))))
(defn interrupt! [client id & [turn-id]]
  (call client :session/interrupt (cond-> {:session/id id} turn-id (assoc :turn/id turn-id))))
(defn approve!
  "Allow a pending request; :by names the decider in the record."
  [client id & {:keys [request-id turn-id by]}]
  (call client :session/approve (cond-> {:session/id id}
                                  (some? request-id) (assoc :request-id request-id)
                                  turn-id (assoc :turn/id turn-id)
                                  by (assoc :by by))))
(defn deny! [client id & {:keys [request-id turn-id message by]}]
  (call client :session/deny (cond-> {:session/id id}
                               (some? request-id) (assoc :request-id request-id)
                               turn-id (assoc :turn/id turn-id)
                               message (assoc :message message)
                               by (assoc :by by))))
(defn close! [client id] (call client :session/close {:session/id id}))
(defn resume! [client id] (call client :session/resume {:session/id id}))
(defn events [client & {:keys [since limit]}]
  (call client :events/read (cond-> {} since (assoc :since since) limit (assoc :limit limit))))

;; ---------------------------------------------------------------------------
;; Waiting
;; ---------------------------------------------------------------------------

(defn await-turn
  "The result of a turn: {:status :answer :error :turn/id :session/id}, or
   {:status :pending} if it has not finished after timeout-ms (the turn keeps
   running). A turn that finished before the call is answered from the
   client's result cache."
  [client turn-id timeout-ms]
  (let [w (promise)]
    (swap! (:waiters client) update turn-id (fnil conj []) w)
    (when-let [r (get @(:turns client) turn-id)] (deliver w r))
    (let [r (deref w timeout-ms ::timeout)]
      (swap! (:waiters client) update turn-id #(vec (remove #{w} %)))
      (if (= ::timeout r) {:status :pending :turn/id turn-id} r))))

(defn await-session
  "Block until (pred session) holds, up to timeout-ms. Returns the session,
   or nil on timeout."
  [client id pred timeout-ms]
  (let [p (promise)
        k [::await (gensym)]]
    (watch! client k (fn [_ st] (let [s (get-in st [:view :sessions id])] (when (and s (pred s)) (deliver p s)))))
    (when-let [s (session client id)] (when (pred s) (deliver p s)))
    (let [r (deref p timeout-ms nil)]
      (unwatch! client k)
      r)))

;; ---------------------------------------------------------------------------
;; Scopes: scripted workflows
;; ---------------------------------------------------------------------------

(defn deny-all
  "The default approval callback: deny, so an unattended script never hangs
   on a prompt or allows something nobody looked at."
  [_request _session]
  [:deny "No approval handler in this script."])

(defn scope
  "A scope owns the sessions opened through it. Options: :on-approval
   (fn [request session] -> :allow | :deny | [:deny message] | nil), where nil
   leaves the request for someone else, such as a person in the TUI."
  [client & {:keys [on-approval label] :or {on-approval deny-all label "script"}}]
  {:client client :sessions (atom []) :cancelled (atom false) :on-approval on-approval :label label})

(defn cancel! [scope] (reset! (:cancelled scope) true))
(defn cancelled? [scope] @(:cancelled scope))

(defn open!
  "Open a session in the scope and wait until it can take a turn. Returns a
   worker map. Throws when the kernel refuses it or it fails to open."
  [scope params & {:keys [timeout-ms] :or {timeout-ms 60000}}]
  (let [{:keys [client]} scope
        id (:session/id (create! client (dissoc params :prompt)))
        _ (swap! (:sessions scope) conj id)
        s (await-session client id #(not= :opening (:status %)) timeout-ms)]
    (cond
      (nil? s) (throw (ex-info (str id " did not open in " timeout-ms "ms") {:code :timeout :session/id id}))
      (= :failed (:status s)) (throw (ex-info (str id " failed to open: " (:error s)) {:code :failed :session/id id}))
      :else {:scope scope :session/id id :provider (:provider s)})))

(defn- answer-approvals!
  "While a worker's turn runs, answer its approval requests with the callback."
  [worker on-approval]
  (let [{:keys [scope] id :session/id} worker
        client (:client scope)
        k [::approvals id (gensym)]]
    (watch! client k
            (fn [e st]
              (when (and (= :session/approval-requested (:event e)) (= id (:session/id e)))
                (future
                  (try
                    (let [decision (on-approval (select-keys e [:request-id :turn/id :tool :detail])
                                                (get-in st [:view :sessions id]))
                          [d msg] (if (vector? decision) decision [decision nil])]
                      (case d
                        :allow (approve! client id :request-id (:request-id e) :turn-id (:turn/id e) :by (:label scope))
                        :deny (deny! client id :request-id (:request-id e) :turn-id (:turn/id e) :message msg :by (:label scope))
                        nil))
                    (catch Throwable _ nil))))))
    k))

(defn turn!
  "Run one turn on a worker and wait for it. Returns {:status :text :error
   :turn/id}, where :status is :completed, :failed, :closed, :timeout or
   :cancelled. A timed-out or cancelled turn is interrupted."
  [worker prompt & {:keys [timeout-ms on-approval] :or {timeout-ms 600000}}]
  (let [{:keys [scope] id :session/id} worker
        client (:client scope)]
    (if (cancelled? scope)
      {:status :cancelled}
      (let [k (answer-approvals! worker (or on-approval (:on-approval scope)))]
        (try
          ;; the kernel enforces the deadline too, so a turn cannot outlive a script that died
          (let [{turn-id :turn/id} (prompt! client id prompt :timeout-ms timeout-ms)
                deadline (+ (System/currentTimeMillis) timeout-ms)
                r (loop []
                    (let [left (- deadline (System/currentTimeMillis))
                          r (await-turn client turn-id (max 1 (min left 250)))]
                      (cond
                        (not= :pending (:status r)) r
                        (cancelled? scope) {:status :cancelled :turn/id turn-id}
                        (<= left 250) {:status :timeout :turn/id turn-id}
                        :else (recur))))]
            (when (#{:timeout :cancelled} (:status r))
              (try (interrupt! client id turn-id) (catch Exception _ nil)))
            {:status (:status r) :text (:answer r) :error (:error r) :turn/id turn-id})
          (finally (unwatch! client k)))))))

(defn exec
  "Run a verifier command. Takes {:program :args :cwd :env :timeout-ms}.
   Returns {:status :succeeded|:failed|:timeout|:cancelled|:error,
   :exit-code :stdout :stderr :duration-ms}."
  [scope {:keys [program args cwd env timeout-ms] :or {timeout-ms 120000}}]
  (if (cancelled? scope)
    {:status :cancelled}
    (let [start (System/currentTimeMillis)]
      (try
        (let [proc (p/process (into [program] args)
                              (cond-> {:out :string :err :string}
                                cwd (assoc :dir cwd)
                                env (assoc :extra-env env)))
              done (.waitFor ^Process (:proc proc) timeout-ms TimeUnit/MILLISECONDS)]
          (if-not done
            (do (p/destroy-tree proc)
                {:status :timeout :duration-ms (- (System/currentTimeMillis) start)})
            (let [{:keys [exit out err]} @proc]
              {:status (if (zero? exit) :succeeded :failed)
               :exit-code exit :stdout out :stderr err
               :duration-ms (- (System/currentTimeMillis) start)})))
        (catch Exception e
          {:status :error :error (ex-message e) :duration-ms (- (System/currentTimeMillis) start)})))))

(defn close-scope!
  "Close every session the scope opened. Errors are ignored: this is cleanup."
  [scope]
  (doseq [id @(:sessions scope)]
    (try (when-not (#{:closed :failed} (:status (session (:client scope) id)))
           (close! (:client scope) id))
         (catch Exception _ nil))))

(defmacro with-scope
  "Connect, run body with a scope bound to `sym`, then close the scope's
   sessions and disconnect, also on error.
     (with-scope [s {:daemon true :on-approval f}] ...)     ; the daemon, started if needed
     (with-scope [s {:port 7980 :on-approval f}] ...)       ; a kernel on a known port
     (with-scope [s {:kernel :local :on-approval f}] ...)   ; one in this process"
  [[sym opts] & body]
  `(let [opts# ~opts
         _# (when (:daemon opts#)
              ((requiring-resolve 'clajent.client.daemon/ensure!) :state-dir (:state-dir opts#)))
         client# (apply connect (mapcat identity (select-keys opts# [:host :port :state-dir :codec :kernel :journal :ext])))]
     (try
       (when-not (await-live client# (:connect-timeout-ms opts# 10000))
         (throw (ex-info "could not reach the kernel" {:code :not-connected :port (:port opts# 7980)})))
       (let [~sym (scope client# :on-approval (:on-approval opts# deny-all) :label (:label opts# "script"))]
         (try ~@body
              (finally (close-scope! ~sym))))
       (finally (disconnect client#)))))
