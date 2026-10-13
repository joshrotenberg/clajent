(ns clajent.public-session-test
  (:require [clojure.test :refer :all]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clajent.session :as session]
            [clajent.core :as core]
            [clajent.internal.session :as managed]
            [clajent.internal.session-request :as request]
            [clajent.internal.claude-duplex :as claude]
            [clajent.internal.codex-connection :as codex]
            [clajent.session-test :as opening]
            [clajent.session-turn-test :as turns]
            [clajent.session-control-test :as controls]
            [clajent.turn-request-test :as no-effects]
            [clajent.process-test :as fixture]
            [clajent.session-structured-result-test :as structured]
            [clajent.session-result-test :as guards]))

(def exports
  {'plan [#'request/plan 1] 'open! [#'managed/open! 2] 'close! [#'managed/close! 1]
   'snapshot [#'managed/snapshot 1] 'capabilities [#'managed/capabilities 1]
   'turn-plan [#'managed/turn-plan 2] 'start-turn! [#'managed/start-turn! 2]
   'turn-signals [#'managed/turn-signals 1] 'await-turn [#'managed/await-turn 2]
   'await-structured-turn [#'managed/await-structured-turn 3]
   'turn-snapshot [#'managed/turn-snapshot 1] 'next-observation! [#'managed/next-observation! 2]
   'interrupt! [#'managed/interrupt! 1] 'control-signals [#'managed/control-signals 1]
   'await-control [#'managed/await-control 2]})

(deftest public-surface-preserves-arguments-return-values-and-exceptions
  (is (= (set (keys exports)) (set (keys (ns-publics 'clajent.session)))))
  (doseq [[name [target arity]] exports]
    (let [public (ns-resolve 'clajent.session name)
          args (take arity [{:literal [nil false "λ"]} 0 nil])
          calls (atom []) result (promise)
          error (ex-info "native contract" {:kind :invalid-input :path [:native]})]
      (is (= (list arity) (map count (:arglists (meta public)))))
      (is (seq (:doc (meta public))))
      (with-redefs-fn {target (fn [& actual] (swap! calls conj actual) result)}
        #(is (identical? result (apply public args))))
      (is (= [args] @calls))
      (with-redefs-fn {target (fn [& _] (throw error))}
        #(is (identical? error (try (apply public args) (catch clojure.lang.ExceptionInfo e e))))))))

(deftest public-preflight-never-launches-or-sends-on-invalid-intent
  (with-redefs [claude/open! (fn [& _] (throw (AssertionError. "No launch")))
                codex/open! (fn [& _] (throw (AssertionError. "No launch")))]
    (let [literal {:provider :codex :cwd "/literal/../directory" :binary " ~/literal --arg "
                   :provider-options {:ephemeral false :config {"extension" [false nil]}}}
          p (no-effects/no-turn-effects (session/plan literal))]
      (is (identical? literal (:request p)))
      (is (= (:binary literal) (get-in p [:process :binary])))
      (is (= :planned (:status p)))
      (is (= [:initialization] (:path (opening/error #(session/open! literal 1))))))
    (doseq [wait [nil false 0 -1 (inc (bigint Integer/MAX_VALUE))]]
      (is (= [:cleanup-timeout-ms]
             (:path (opening/error #(session/open! {:provider :claude :cwd "/tmp"} wait)))))))
  (no-effects/no-turn-effects
    (doseq [call [#(session/close! nil) #(session/snapshot {}) #(session/capabilities nil)
                  #(session/start-turn! {} {:prompt "literal"}) #(session/turn-plan nil {:prompt "literal"})
                  #(session/turn-signals nil) #(session/await-turn nil 1)
                  #(session/await-structured-turn nil :json-document 1) #(session/turn-snapshot nil)
                  #(session/next-observation! nil 0) #(session/interrupt! nil)
                  #(session/control-signals nil) #(session/await-control nil 1)]]
      (is (= :invalid-input (:kind (opening/error call)))))))

(deftest public-owned-control-settlement-reuse-and-close-with-synthetic-peers
  (doseq [provider [:claude :codex]]
    (fixture/with-fixture [cwd {"managed" true "turn_cases" [{"mode" "controlled"} {"text" "λ\nfinal literal"}]}]
      (let [req (opening/opening provider cwd) captured (atom nil)
            native-open (case provider :claude claude/open! :codex codex/open!)
            capture (fn [opts] (let [conn (native-open opts)] (reset! captured conn) conn))
            _ (.setExecutable (io/file (:binary req)) true)
            opened (with-redefs [claude/open! (if (= provider :claude) capture claude/open!)
                                codex/open! (if (= provider :codex) capture codex/open!)]
                     (session/open! req 5000))
            h (:handle opened)]
        (try
          (is (= :opened (:status opened)))
          (fixture/wait-ready! cwd)
          (let [caps (session/capabilities h) prompt "λ\n$(literal)"
                turn (session/start-turn! h {:prompt prompt})]
            (is (= :public (:surface caps)))
            (is (= (set (map keyword (keys exports))) (set (keys (:common caps)))))
            (loop [n 0]
              (let [view (session/turn-snapshot turn)]
                (when-not (and (= :running (:phase view)) (not (str/blank? (:text-preview view))))
                  (when (> n 400) (throw (ex-info "Fixture partial missing" {})))
                  (Thread/sleep 5) (recur (inc n)))))
            (is (= :written (:status (deref (get-in (session/turn-signals turn) [:native :written]) 2000 ::stuck))))
            (is (= :pending (:status (session/await-turn turn 1))))
            (is (= :busy (:kind (opening/error #(session/start-turn! h {:prompt "overlap"})))))
            (is (= 1 (count (turns/inputs provider cwd))))
            (let [control (session/interrupt! turn) receipt (session/await-control control 2000)]
              (is (= :acknowledged (:status receipt)))
              (is (not (contains? receipt :answer)))
              (is (= :written (:status (deref (get-in (session/control-signals control) [:native :written]) 2000 ::stuck))))
              (is (= :pending (:status (session/await-turn turn 1))))
              ;; Synthetic fixture command only, not a public fallback/control.
              (controls/finish! provider @captured cwd)
              (let [root (session/await-turn turn 2000)]
                (is (= (case provider :claude :failed :codex :interrupted) (:status root)))
                (is (nil? (:answer root))))
              (is (= receipt (session/await-control control 1))))
            (let [request {:prompt "explicit reuse"}
                  _ (is (identical? request (:request (session/turn-plan h request))))
                  reuse (session/start-turn! h request) root (session/await-turn reuse 2000)]
              (is (= :completed (:status root)))
              (is (= "λ\nfinal literal" (:answer root)))
              (is (= :completed (:phase (session/turn-snapshot reuse))))
              (is (true? (:result-realized? (session/turn-snapshot reuse))))
              (is (contains? #{:observed :empty} (:status (session/next-observation! reuse 0))))
              (is (= 2 (count (turns/inputs provider cwd))))
              (is (= 1 (count (controls/controls provider cwd)))))
            (let [closed (session/close! h)]
              (is (= :closed (:status closed)))
              (is (false? (get-in (session/snapshot h) [:connection :alive?])))
              (is (= closed (session/close! h)))
              (is (= caps (session/capabilities h)))
              (is (= :connection-not-ready (:reason (opening/error #(session/start-turn! h {:prompt "late"})))))))
          (finally (when h (session/close! h))))))))

(deftest existing-one-shot-core-remains-separate-and-compatible
  (is (= #{'plan 'start! 'run! 'snapshot 'cancel!} (set (keys (ns-publics 'clajent.core)))))
  (doseq [provider [:claude :codex]]
    (fixture/with-fixture [cwd {"text" "one-shot literal"}]
      (let [request (fixture/request provider cwd)
            p (core/plan request {:binary fixture/fixture-binary})
            result (core/run! request {:binary fixture/fixture-binary})]
        (is (= provider (:provider p)))
        (is (= :completed (:status result)))
        (is (= "one-shot literal" (:text result)))))))

(deftest public-structured-reports-retain-native-root-and-local-output-scope
  (doseq [provider [:claude :codex]]
    (structured/with-session [h conn cwd provider
                              {"managed" true "turn_cases"
                               [(case provider :claude {"omit_result" true "structured_output" false}
                                               :codex {"text" "false"})
                                {"text" "  {literal text}  " "structured_output" nil}]} true]
      (let [turn (session/start-turn! h (structured/request provider true))
            native (get-in (session/turn-signals turn) [:native :result])
            raw (deref native 2000 ::stuck)
            report (guards/no-new-effects
                     (session/await-structured-turn turn (structured/format-for provider) 1))]
        (is (= :completed (:status raw) (get-in report [:root :status])))
        (is (= {:status :decoded :data false} (:output report)))
        (is (identical? native (get-in (session/turn-signals turn) [:native :result])))
        (when (= provider :claude)
          (is (= :structured-only-result
                 (:reason (opening/error #(session/await-turn turn 1))))))
        (let [reuse (session/start-turn! h (structured/request provider true))
              text (session/await-turn reuse 2000)]
          (is (= "  {literal text}  " (:answer text)))
          (is (= :completed (:status text)))
          (when (= provider :codex)
            (is (= {:status :error :reason :invalid-json-document}
                   (:output (session/await-structured-turn reuse :json-document 1))))))
        (is (= 2 (count (turns/inputs provider cwd))))
        (is (= :closed (:status (session/close! h))))
        (is (= report (guards/no-new-effects
                       (session/await-structured-turn turn (structured/format-for provider) 1))))
        (is (false? (fixture/fixture-alive? cwd)))))))

(deftest public-structured-invalid-intent-does-not-wait-or-send
  (doseq [provider [:claude :codex]]
    (structured/with-session [h conn cwd provider
                              {"managed" true "turn_cases" [{"mode" "gated"}]} false]
      (let [turn (session/start-turn! h (structured/request provider false))]
        (fixture/wait-file! cwd "turn-ready")
        (doseq [[format wait path reason]
                [[(structured/format-for provider) 0 [:timeout-ms] :invalid-value]
                 [nil 1 [:format] :unsupported-format]
                 [(if (= :claude provider) :json-document :native-structured-output)
                  1 [:format] :unsupported-format]]]
          (is (= {:kind :invalid-input :path path :reason reason}
                 (guards/no-new-effects
                  (opening/error #(session/await-structured-turn turn format wait))))))
        (is (= {:kind :unsupported-configuration :stage :structured-result :reason :schema-not-requested}
               (guards/no-new-effects
                (opening/error #(session/await-structured-turn turn (structured/format-for provider) 1)))))
        (is (= :pending (:status (session/await-turn turn 1))))
        (is (= 1 (count (turns/inputs provider cwd))))
        (spit (io/file cwd "turn-release") "")
        (is (= :completed (:status (session/await-turn turn 2000))))))))
