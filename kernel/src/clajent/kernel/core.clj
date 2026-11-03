(ns agent.kernel.core
  "Kernel entry point: recover the journal, register the built-in ops as
   commands, load extensions, serve RPC, and optionally nREPL.

     bb kernel [--port 7980] [--nrepl 1667] [--journal data/journal.edn] [--ext ns ...]"
  (:require
   [babashka.cli :as cli]
   [babashka.nrepl.server :as nrepl]
   [agent.kernel.events :as events]
   [agent.kernel.registry :as registry :refer [register!]]
   [agent.kernel.rpc :as rpc]
   [agent.kernel.sessions :as sessions]))

(def default-port 7980)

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
  (register! :kernel/info {:kind :command :doc "Seq, session count and defaults"
                           :handler (fn [_ _] {:seq (events/current-seq)
                                               :sessions (count (:sessions (events/view)))
                                               :defaults (dissoc sessions/defaults :codex)})})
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
    (doseq [ns-sym ext] (require ns-sym))
    (when port (rpc/start! port))
    (events/publish! {:event :kernel/started :port port :replayed replayed})
    {:port port :replayed replayed}))

(defn -main [& args]
  (let [{:keys [port nrepl journal ext]}
        (cli/parse-opts args {:coerce {:port :long :nrepl :long :ext [:symbol]}})
        opts {:port (or port default-port)
              :journal (or journal "data/journal.edn")
              :ext (or ext '[agent.ext.examples])}
        {:keys [replayed]} (start! opts)]
    (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable sessions/close-all!))
    (when nrepl
      (nrepl/start-server! {:host "127.0.0.1" :port nrepl})
      (spit ".nrepl-port" nrepl))
    (println (str "agent kernel on 127.0.0.1:" (:port opts)
                  "  journal " (:journal opts) " (" replayed " events replayed)"
                  (when nrepl (str "  nrepl " nrepl))))
    @(promise)))
