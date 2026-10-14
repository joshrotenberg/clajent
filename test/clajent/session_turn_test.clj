(ns clajent.session-turn-test
  (:require [clojure.test :refer :all]
            [clojure.java.io :as io]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [clajent.turn-request-test :as fixture-session]
            [clajent.codex-connection-test :as codex-peer]
            [clajent.internal.session :as session]
            [clajent.internal.codex-turn :as codex-turn]
            [clajent.internal.claude-turn :as claude-turn]
            [clajent.internal.owned-stdio :as stdio]))

(defn seen [cwd]
  (if (.exists (io/file cwd "seen.jsonl"))
    (mapv json/read-str (str/split-lines (slurp (io/file cwd "seen.jsonl")))) []))
(defn inputs [provider cwd]
  (filterv #(if (= provider :claude) (= "user" (get % "type")) (= "turn/start" (get % "method"))) (seen cwd)))
(defn error [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))

(deftest native-signals-are-original-distinct-and-not-completion
  (doseq [provider [:claude :codex]]
    (fixture-session/with-session [h conn cwd provider {"managed" true "turn_cases" [{"mode" "gated"} {}]} false]
      (let [native-start (case provider :claude claude-turn/start! :codex codex-turn/start!)
            captured (atom nil) arities (atom [])
            capture (fn [& args] (swap! arities conj (count args))
                      (let [op (apply native-start args)] (reset! captured op) op))
            prompt "λ\n$(literal)"
            op (with-redefs [claude-turn/start! (if (= provider :claude) capture claude-turn/start!)
                             codex-turn/start! (if (= provider :codex) capture codex-turn/start!)]
                 (session/start-turn! h {:prompt prompt}))
            view (session/turn-signals op) signals (:native view)]
        (is (= provider (:provider view)))
        (is (= (case provider :claude :claude-duplex :codex :codex-app-server) (:transport view)))
        (is (identical? (:written @captured) (:written signals)))
        (is (identical? (:result @captured) (:result signals)))
        (is (not (str/includes? (pr-str op) prompt)))
        (is (not (contains? view :ack)))
        (let [native-poll stdio/next-message! caller (Thread/currentThread)]
          (fixture-session/no-turn-effects ; signal access allocates no worker/lease/write.
            ;; The already-started native worker must keep reading its queue. Guard
            ;; only the inspecting caller, not concurrent projection activity.
            (with-redefs [stdio/next-message!
                          (fn [& args]
                            (when (identical? caller (Thread/currentThread))
                              (throw (AssertionError. "No inspecting-thread frame consumption")))
                            (apply native-poll args))]
              (is (= view (session/turn-signals op))))))
        (clajent.process-test/wait-file! cwd "turn-ready")
        (is (= :written (:status (deref (:written signals) 2000 ::stuck))))
        (if (= provider :claude)
          (do (is (identical? (:session @captured) (:session-context signals)))
              (is (= "synthetic-session" (:id (deref (:session-context signals) 2000 ::stuck))))
              (is (not (contains? signals :start-ack)))
              (is (not (contains? signals :observed-turn))))
          (do (is (identical? (:ack @captured) (:start-ack signals)))
              (is (identical? (:started @captured) (:observed-turn signals)))
              (is (= :ok (:status (deref (:start-ack signals) 2000 ::stuck))))
              (is (= :started (:status (deref (:observed-turn signals) 2000 ::stuck))))
              (is (not (contains? signals :session-context)))))
        (is (= ::pending (deref (:result signals) 20 ::pending)))
        (is (= :busy (:kind (error #(session/start-turn! h {:prompt "overlap"})))))
        (is (= 1 (count (inputs provider cwd))))
        (spit (io/file cwd "turn-release") "")
        (let [result (deref (:result signals) 2000 ::stuck)
              req (cond-> {:prompt "second"} (= provider :codex) (assoc :provider-options {:model nil :output-schema false}))
              op2 (with-redefs [claude-turn/start! (if (= provider :claude) capture claude-turn/start!)
                               codex-turn/start! (if (= provider :codex) capture codex-turn/start!)]
                    (session/start-turn! h req))
              r2 (deref (get-in (session/turn-signals op2) [:native :result]) 2000 ::stuck)]
          (is (= :completed (:status result)))
          (is (= :completed (:status r2)))
          (is (= 2 (count (inputs provider cwd))))
          (is (= (case provider :claude [2 2] :codex [3 4]) @arities))
          (if (= provider :claude)
            (do (is (= "Final managed answer" (:text result)))
                (is (= {"type" "user" "message" {"role" "user" "content" prompt} "parent_tool_use_id" nil}
                       (first (inputs provider cwd))))
                (is (= (:session result) (:session r2)))
                (is (= [0 1] [(:turn-index result) (:turn-index r2)])))
            (do (is (= "Final fixture answer" (:text result)))
                (is (= "turn-1" (:turn-id result)))
                (is (= "turn-2" (:turn-id r2)))
                (is (= (:thread result) (:thread r2)))
                (is (= (get-in (first (inputs provider cwd)) ["params" "threadId"]) (get-in result [:thread :id])))
                (is (= prompt (get-in (first (inputs provider cwd)) ["params" "input" 0 "text"])))
                (is (contains? (get (last (inputs provider cwd)) "params") "model"))
                (is (nil? (get-in (last (inputs provider cwd)) ["params" "model"])))
                (is (false? (get-in (last (inputs provider cwd)) ["params" "outputSchema"])))
                (is (= (get (last (inputs provider cwd)) "params") (:start-params r2))))))
        (session/close! h)
        (is (= :connection-not-ready (:reason (error #(session/start-turn! h {:prompt "late"})))))
        (is (= 2 (count (inputs provider cwd))))))))

(deftest native-root-error-and-reuse-are-not-turned-into-success
  (doseq [provider [:claude :codex]]
    (let [failure-case (case provider :claude {"is_error" true "subtype" "error_during_execution" "text" "native failure"}
                                     :codex {"status" "failed" "omit_final" true})]
      (fixture-session/with-session [h conn cwd provider {"managed" true "turn_cases" [failure-case {}]} false]
        (let [op (session/start-turn! h {:prompt "first"})
              r (deref (get-in (session/turn-signals op) [:native :result]) 2000 ::stuck)
              next-op (session/start-turn! h {:prompt "reuse"})
              next-r (deref (get-in (session/turn-signals next-op) [:native :result]) 2000 ::stuck)]
          (is (= :failed (:status r)))
          (is (= :turn-failed (get-in r [:error :reason])))
          (is (= :completed (:status next-r)))
          (is (= 2 (count (inputs provider cwd))))
          (is (= :ready (get-in (session/snapshot h) [:connection :phase]))))))))

(deftest preflight-validity-never-reserves-against-later-closure
  (doseq [provider [:claude :codex]]
    (fixture-session/with-session [h conn cwd provider {"managed" true} false]
      (let [native-start (case provider :claude claude-turn/start! :codex codex-turn/start!)
            calls (atom 0)
            close-before-start (fn [& args] (swap! calls inc) (stdio/close! conn) (apply native-start args))
            req {:prompt "never written"} p (session/turn-plan h req)
            e (with-redefs [claude-turn/start! (if (= provider :claude) close-before-start claude-turn/start!)
                            codex-turn/start! (if (= provider :codex) close-before-start codex-turn/start!)]
                (error #(session/start-turn! h req)))]
        (is (= :planned (:status p)))
        (is (= {:kind :invalid-input :path [:session] :reason :connection-not-ready} e))
        (is (= 1 @calls))
        (is (empty? (inputs provider cwd)))
        (is (nil? (:owner @(:consumer conn))))))))

(deftest capability-change-after-preflight-is-rechecked-by-native-starter
  (fixture-session/with-session [h conn cwd :codex {} true]
    (let [start codex-turn/start! calls (atom 0)
          req {:prompt "never written" :provider-options {:permissions ""}}
          p (session/turn-plan h req)
          e (with-redefs [codex-turn/start! (fn [& args]
                                            (swap! calls inc)
                                            ;; Fault injection only; not a public capability-update API.
                                            (swap! (:state conn) assoc :experimental-api? false)
                                            (apply start args))]
              (error #(session/start-turn! h req)))]
      (is (= :planned (:status p)))
      (is (= {:kind :invalid-input :path [:provider-options :permissions] :reason :experimental-api-required
              :feature "turn/start.permissions"} e))
      (is (= 1 @calls))
      (is (empty? (inputs :codex cwd)))
      (is (nil? (:owner @(:consumer conn))))
      (is (zero? (get-in (clajent.internal.codex-connection/snapshot conn) [:rpc :pending-count]))))))

(deftest invalid-input-and-wrong-operations-never-reach-native-start
  (doseq [provider [:claude :codex]]
    (fixture-session/with-session [h conn cwd provider {} false]
      (fixture-session/no-turn-effects
        (doseq [req [{:prompt nil} {:prompt "x\u0000y"} {:prompt "literal" :thread-id "foreign"}]]
          (is (= :invalid-input (:kind (error #(session/start-turn! h req))))))
        (is (= :invalid-input (:kind (error #(session/start-turn! h {:prompt "literal" :provider-options nil}))))))
      (is (empty? (inputs provider cwd)))))
  (doseq [op [nil {} {:native {:result (promise)}}]]
    (is (= {:kind :invalid-input :path [:turn] :reason :invalid-value} (error #(session/turn-signals op)))))
  (is (= [:handle] (:path (error #(session/start-turn! {} {:prompt "literal"}))))))

(deftest synchronous-native-failure-is-sanitized-with-unknown-effects-and-no-retry
  (fixture-session/with-session [h conn cwd :codex {} false]
    (let [secret (apply str (repeat 10000 "private"))]
      (doseq [throwable [(RuntimeException. secret)
                        (ex-info secret {:kind :rpc :reason :turn-start :rpc-error {"code" -32001 "message" secret "data" secret}
                                         :handle h :request secret})]]
        (let [calls (atom 0)
              e (with-redefs [codex-turn/start! (fn [& _] (swap! calls inc) (throw throwable))]
                  (error #(session/start-turn! h {:prompt "literal"})))]
          (is (= 1 @calls))
          (is (= :turn-start (:reason e)))
          (is (= :unknown (:native-effects e)))
          (is (= :turn-start (:stage e)))
          (is (= :codex-app-server (:transport e)))
          (is (< (count (pr-str e)) 250))
          (is (not (str/includes? (pr-str e) secret)))
          (is (not (contains? e :handle)))
          (is (empty? (inputs :codex cwd))))))))

(deftest native-frame-rejection-does-not-write-or-strand-the-stream
  (doseq [provider [:claude :codex]]
    (fixture-session/with-session [h conn cwd provider {"managed" true} false]
      (let [prompt (apply str (repeat 1100000 "x"))
            e (error #(session/start-turn! h {:prompt prompt}))]
        (is (= :invalid-input (:kind e)))
        (is (= :write-too-large (:reason e)))
        (is (= [:session] (:path e)))
        (is (empty? (inputs provider cwd)))
        (is (nil? (:owner @(:consumer conn))))
        (is (= :ready (get-in (session/snapshot h) [:connection :phase])))
        (is (not (str/includes? (pr-str e) prompt)))
        ;; This is a deliberate different caller request, never an automatic retry.
        (let [op (session/start-turn! h {:prompt "small explicit reuse"})
              result (deref (get-in (session/turn-signals op) [:native :result]) 2000 ::stuck)]
          (is (= :completed (:status result)))
          (is (= 1 (count (inputs provider cwd))))
          (when (= provider :claude)
            ;; Preserve native local-index bookkeeping; it is not a provider turn ID.
            (is (= 1 (:turn-index result)))))))))
