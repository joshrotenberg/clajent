;; Ask a worker to fix something, check the fix with a command, and send the
;; failing output back for one revision.
;;
;;   bb --config client/bb.edn script client/examples/verify_fix.clj --issue "..." --check "bb test" [--provider codex]
;;       [--model M] [--cwd DIR] [--approve all] [--remote]
;;
;; Without --remote the agent runs in a kernel inside this process; with it,
;; the script drives sessions on the kernel daemon (started if needed), or on
;; the kernel at --port.
(require '[clajent.client :as a]
         '[babashka.cli :as cli]
         '[clojure.string :as str])

(let [{:keys [issue check provider model cwd remote port approve]}
      (cli/parse-opts *command-line-args* {:coerce {:port :long :provider :keyword}})
      [program & args] (str/split check #"\s+")
      verify {:program program :args (vec args) :cwd cwd :timeout-ms 120000}
      result
      (a/with-scope [scope (merge (cond port {:port port} remote {:daemon true} :else {:kernel :local})
                                  ;; tool requests are denied unless --approve all
                                  (when (= "all" approve) {:on-approval (fn [_ _] :allow)}))]
        (let [worker (a/open! scope (cond-> {:provider (or provider :codex)}
                                      model (assoc :model model)
                                      cwd (assoc :cwd cwd)))]
          (loop [attempt 1
                 prompt (str "Fix the problem described below.\n" issue)]
            (let [turn (a/turn! worker prompt :timeout-ms 600000)]
              (when (not= :completed (:status turn))
                (throw (ex-info (str "worker turn ended " (name (:status turn))) turn)))
              (let [check (a/exec scope verify)]
                (cond
                  (= :succeeded (:status check)) {:accepted true :attempt attempt :summary (:text turn)}
                  (not= :failed (:status check)) (throw (ex-info (str "verifier ended " (name (:status check))) check))
                  (= attempt 2) (throw (ex-info "the check still fails after one revision" check))
                  :else (recur 2 (str "Revise the fix using this check output as evidence:\n"
                                      (let [out (str (:stdout check) "\n" (:stderr check))]
                                        (subs out (max 0 (- (count out) 12000))))))))))))]
  (prn result))
