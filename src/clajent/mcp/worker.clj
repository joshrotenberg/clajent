(ns clajent.mcp.worker
  "The process that runs a detached run (see clajent.mcp.engine/spawn's
  :detached). The embedding application's launcher starts it, in a process
  session of its own with closed stdin and redirected output, using its own
  pinned runtime command, and gives it references only: the store's reopen
  specification, the run id and the launch token. The prompt and the rest of
  the assignment are read from the store, from the specification the launching
  engine froze there.

  The worker opens its own store connection, claims the run's ticket under its
  own owner identity (a duplicate or expired claim starts no provider), runs
  the turn the way an ordinary run does, and exits only after its terminal
  result is committed."
  (:refer-clojure :exclude [run!])
  (:require [clojure.edn :as edn]
            [clajent.mcp.engine :as engine]
            [clajent.mcp.store :as store]))

(def close-ms
  "How long run! waits for the store to close. A store write still blocked
  after the engine closed can hold the store's lock; the worker exits anyway."
  10000)

(defn- close-store!
  "Close store s on a daemon thread, waiting at most close-ms."
  [s]
  (.join (doto (Thread. ^Runnable #(try (store/close! s) (catch Throwable _)) "clajent-mcp-worker-close")
           (.setDaemon true)
           (.start))
         (long close-ms)))

(defn run!
  "Run detached run rid. reopen is the store's reopen specification (see
  clajent.mcp.store/reopen-spec), token the run's launch token. Returns
  {:run rid :status s}, s one of

  - :committed  the turn ran and its terminal result is in the store
  - :not-claimed  the ticket was already claimed, expired or not this token's:
                  no provider was started
  - :not-committed  the turn ran, but its terminal result could not be
                    written, after bounded retries and a last attempt when the
                    engine closed (reported on stderr); the provider is never
                    run again to recover it

  The engine is closed before it returns, and the store closed or, when a
  write still holds it, left to the process's exit after close-ms."
  [{:keys [reopen run token]}]
  (let [s (store/reopen reopen)]
    (try
      (let [eng (engine/engine {:store s})
            status (try (if-let [spec (engine/claim-detached! eng run token)]
                          (engine/run-detached! eng spec)
                          :not-claimed)
                        (catch Throwable e (engine/close! eng) (throw e)))
            {:keys [ledger]} (engine/close! eng)]
        ;; close! tries unsettled writes once more: a result it wrote is committed
        {:run run
         :status (if (and (= :not-committed status)
                          (not-any? #(= run (:run %)) ledger)
                          (= "finished" (:state (try (store/run s run) (catch Throwable _ nil)))))
                   :committed
                   status)})
      (finally (close-store! s)))))

(defn- parse-args
  "{:reopen :run :token} from the command line: --store EDN, --run id, --token token."
  [args]
  (let [m (into {} (map vec) (partition 2 args))]
    {:reopen (some-> (get m "--store") edn/read-string)
     :run (get m "--run")
     :token (get m "--token")}))

(defn -main
  "Run a detached run: --store <reopen specification as EDN> --run <run id>
  --token <launch token>. Exits 0 when the run was settled or was not ours to
  run (a duplicate or expired launch), nonzero when its terminal result could
  not be committed or the arguments are unusable."
  [& args]
  (let [{:keys [reopen run token] :as a} (parse-args args)
        code (cond
               (not (and (map? reopen) run token))
               (do (binding [*out* *err*] (println "usage: worker --store <spec> --run <id> --token <token>")) 2)
               :else
               (try (if (= :not-committed (:status (run! a))) 1 0)
                    (catch Throwable e
                      (binding [*out* *err*] (println (str "clajent.mcp.worker: run " run ": " (ex-message e))))
                      1)))]
    (shutdown-agents)
    (System/exit code)))
