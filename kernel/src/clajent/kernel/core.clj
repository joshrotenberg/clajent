(ns clajent.kernel.core
  "Kernel entry point: recover the journal, register the built-in ops as
   commands, load extensions, serve RPC, and optionally nREPL.

     bb --config kernel/bb.edn kernel [--state-dir DIR] [--port 7980] [--nrepl 1667] [--journal FILE] [--ext ns ...]

   One kernel per state directory (default $CLAJENT_KERNEL_HOME, else
   ~/.local/state/clajent/kernel). It writes a port file there so clients can
   find it; --port 0 picks a free port."
  (:require
   [clajent.protocol.paths :as paths]
   [babashka.cli :as cli]
   [babashka.nrepl.server :as nrepl]
   [clajent.kernel.daemon :as daemon]
   [clajent.kernel.events :as events]
   [clajent.kernel.registry :as registry :refer [register!]]
   [clajent.kernel.rpc :as rpc]
   [clajent.kernel.sessions :as sessions]
   [clojure.java.io :as io]))

(defonce ^:private daemon-info (atom nil))

(defn- sid [params]
  (or (:session/id params) (throw (ex-info "missing :session/id" {:params params}))))

(defn register-builtins! []
  (register! :ping {:kind :command :doc "Liveness check" :handler (fn [_ _] :pong)})
  (register! :ops/list
             {:kind :command :doc "Every op the kernel answers, built-in or extension"
              :handler (fn [_ _]
                         (->> (registry/of-kind :command)
                              (map #(select-keys % [:id :doc :required :params :tui]))
                              (sort-by :id) vec))})
  (register! :extensions/list {:kind :command :doc "The registry as data" :handler (fn [_ _] (registry/summary))})
  (register! :kernel/info {:kind :command :doc "Seq, session count, defaults, and pid and state dir when a daemon"
                           :handler (fn [_ _] (merge {:seq (events/current-seq)
                                                      :sessions (count (:sessions (events/view)))
                                                      :defaults (dissoc sessions/defaults :codex)}
                                                     @daemon-info))})
  (register! :kernel/shutdown {:kind :command :doc "Stop a daemon kernel: close its sessions and exit"
                               :handler (fn [_ _]
                                          (when-not @daemon-info
                                            (throw (ex-info "only a daemon kernel can be shut down over RPC"
                                                            {:code :unsupported})))
                                          ;; exit after the reply is on its way; shutdown hooks close sessions
                                          (future (Thread/sleep 200) (System/exit 0))
                                          {:status :shutting-down :pid (:pid @daemon-info)})})
  (register! :events/subscribe
             {:kind :command :doc "Stream events, after :since if given, else from a snapshot"
              :params [:since]
              :handler (fn [{:keys [since]} {:keys [subscribe!]}]
                         (when-not subscribe!
                           (throw (ex-info "subscribe needs a streaming connection" {:code :unsupported})))
                         (subscribe! since))})
  (register! :events/read
             {:kind :command :doc "Up to :limit (default 64, at most 256) buffered events after :since, without subscribing"
              :params [:since :limit]
              :handler (fn [{:keys [since limit] :or {limit 64}} _]
                         (when-not (and (int? limit) (<= 1 limit 256))
                           (throw (ex-info ":limit must be 1 to 256" {:code :invalid-params})))
                         (events/read-page since limit))})
  (register! :sessions/list {:kind :command :doc "Every session in the view"
                             :handler (fn [_ _] (vec (vals (:sessions (events/view)))))})
  (register! :session/get {:kind :command :doc "One session" :required [:session/id]
                           :handler (fn [p _] (or (sessions/session (sid p))
                                                  (throw (ex-info (str "no session " (sid p))
                                                                  {:code :not-found :session/id (sid p)}))))})
  (register! :session/create
             {:kind :command :doc "Open a session, optionally with a first prompt"
              :params [:provider :model :prompt :cwd :title :provider-options :binary]
              :handler (fn [p _] (sessions/create! p))})
  (register! :session/prompt {:kind :command :doc "Start a turn; returns its :turn/id. :timeout-ms interrupts it if it runs longer"
                              :required [:session/id :prompt] :params [:timeout-ms]
                              :handler (fn [p _]
                                         (when-not (or (nil? (:timeout-ms p)) (pos-int? (:timeout-ms p)))
                                           (throw (ex-info ":timeout-ms must be a positive integer" {:code :invalid-params})))
                                         (sessions/prompt! (sid p) (:prompt p) :timeout-ms (:timeout-ms p)))})
  (register! :session/interrupt {:kind :command :doc "Interrupt a turn (the running one if no :turn/id)"
                                 :required [:session/id] :params [:turn/id]
                                 :handler (fn [p _] (sessions/interrupt! (sid p) (:turn/id p)))})
  (register! :session/close {:kind :command :doc "Stop the session's process" :required [:session/id]
                             :handler (fn [p _] (sessions/close! (sid p)))})
  (register! :session/approve {:kind :command :doc "Allow a pending tool request (the first one if no :request-id)"
                               :required [:session/id] :params [:request-id :turn/id :by]
                               :handler (fn [p _] (sessions/approve! (sid p) p))})
  (register! :session/deny {:kind :command :doc "Deny a pending tool request (the first one if no :request-id)"
                            :required [:session/id] :params [:request-id :turn/id :message :by]
                            :handler (fn [p _] (sessions/deny! (sid p) p))})
  (register! :kernel/compact {:kind :command :doc "Replace the journal with a checkpoint of the current view"
                              :handler (fn [_ _] {:replaced-lines (events/compact!) :seq (events/current-seq)})})
  (register! :session/resume {:kind :command :doc "Reattach a detached Claude session" :required [:session/id]
                              :handler (fn [p _] (sessions/resume! (sid p)))}))

(defonce ^:private running (atom false))

(defn running? [] @running)

(defn reset-state!
  "Stop sessions and clear the registry and event state, so a test can start
   a fresh kernel in this process."
  []
  (reset! running false)
  (sessions/reset-state!)
  (registry/reset-state!)
  (events/reset-state!))

(defn start!
  "Start a kernel in this process. Returns {:port :replayed}. Without :port
   it serves no socket (an embedded kernel); without :journal it keeps none."
  [{:keys [port journal ext]}]
  (reset! running true)
  (let [replayed (events/recover! journal)]
    (when (> replayed events/compact-threshold) (events/compact!))
    (sessions/detach-orphans!)
    (register-builtins!)
    ;; an extension registers at load, or in an install! fn the kernel calls
    (doseq [ns-sym ext]
      (require ns-sym)
      (when-let [install (ns-resolve ns-sym 'install!)] (install)))
    ;; extensions may have registered reducers: fold the journal again through them
    (events/refold!)
    (let [port (when port (.getLocalPort ^java.net.ServerSocket (rpc/start! port)))]
      (events/publish! {:event :kernel/started :port port :replayed replayed})
      {:port port :replayed replayed})))

(defn -main [& args]
  (let [{:keys [port nrepl journal ext state-dir]}
        (cli/parse-opts args {:coerce {:port :long :nrepl :long :ext [:symbol]}})
        dir (paths/state-dir state-dir)]
    (when-not (daemon/acquire-lock! dir)
      (binding [*out* *err*]
        (println (str "a kernel already runs for " dir
                      (when-let [{:keys [pid port]} (paths/read-port-file dir)]
                        (str " (pid " pid ", port " port ")")))))
      (System/exit 1))
    (let [journal (or journal (paths/journal dir))
          {:keys [port replayed]} (start! {:port (if (some? port) port paths/default-port)
                                           :journal journal
                                           :ext (or ext '[clajent.kernel.ext.tasks])})
          pid (daemon/own-pid)
          info {:port port :pid pid :state-dir dir :journal journal
                :started (System/currentTimeMillis) :nrepl nrepl}]
      (reset! daemon-info info)
      (daemon/write-port-file! dir info)
      (.addShutdownHook (Runtime/getRuntime)
                        (Thread. ^Runnable (fn []
                                             (sessions/close-all!)
                                             (daemon/remove-port-file! dir pid))))
      (when nrepl
        (nrepl/start-server! {:host "127.0.0.1" :port nrepl})
        (spit (io/file dir ".nrepl-port") nrepl))
      (println (str "agent kernel pid " pid " on 127.0.0.1:" port
                    "  state " dir " (" replayed " events replayed)"
                    (when nrepl (str "  nrepl " nrepl))))
      @(promise))))
