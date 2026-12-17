(ns clajent.public-session-test
  (:require [clojure.test :refer [deftest is]]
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
            [clajent.process-test :as fixture]))

(def exports
  {'plan [#'request/plan 1] 'open! [#'managed/open! 2] 'close! [#'managed/close! 1]
   'snapshot [#'managed/snapshot 1] 'capabilities [#'managed/capabilities 1]
   'turn-plan [#'managed/turn-plan 2] 'start-turn! [#'managed/start-turn! 2]
   'cancel-turn! [#'managed/cancel-turn! 1]
   'turn-signals [#'managed/turn-signals 1] 'await-turn [#'managed/await-turn 2]
   'turn-snapshot [#'managed/turn-snapshot 1] 'next-observation! [#'managed/next-observation! 2]
   'next-root-observation! [#'managed/next-root-observation! 2]
   'pending-callbacks [#'managed/pending-callbacks 1] 'respond-callback! [#'managed/respond-callback! 3]
   'interrupt! [#'managed/interrupt! 1] 'control-signals [#'managed/control-signals 1]
   'await-control [#'managed/await-control 2]})

(deftest public-surface-preserves-arguments-return-values-and-exceptions
  (is (= (set (keys exports)) (set (keys (ns-publics 'clajent.session)))))
  (doseq [[name [target arity]] exports]
    (let [public (ns-resolve 'clajent.session name)
          args (take arity [{:literal [nil false "λ"]} 0 "accept"])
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
                  #(session/turn-signals nil) #(session/await-turn nil 1) #(session/turn-snapshot nil)
                  #(session/cancel-turn! nil)
                  #(session/next-observation! nil 0) #(session/next-root-observation! nil 0)
                  #(session/pending-callbacks nil) #(session/respond-callback! nil "id" "accept")
                  #(session/interrupt! nil)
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
            (let [before (session/turn-snapshot turn)]
              (is (nat-int? (:last-event-ms before)))
              (Thread/sleep 300)
              (is (<= (+ 100 (:last-event-ms before))
                      (:last-event-ms (session/turn-snapshot turn)))))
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
            ;; Owned turns have no deadline path, so an idle timeout is refused, not ignored.
            (let [error (opening/error #(session/turn-plan h {:prompt "idle" :idle-timeout-ms 100}))]
              (is (= :invalid-input (:kind error)))
              (is (= [:idle-timeout-ms] (:path error)))
              (is (= :invalid-input
                     (:kind (opening/error #(session/start-turn! h {:prompt "idle" :idle-timeout-ms 100}))))))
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
  (is (= #{'plan 'start! 'run! 'plan-prepared 'start-prepared!
           'snapshot 'cancel! 'events 'conversation 'turn!}
         (set (keys (ns-publics 'clajent.core)))))
  (doseq [provider [:claude :codex]]
    (fixture/with-fixture [cwd {"text" "one-shot literal"}]
      (let [request (fixture/request provider cwd)
            p (core/plan request {:binary fixture/fixture-binary})
            result (core/run! request {:binary fixture/fixture-binary})]
        (is (= provider (:provider p)))
        (is (= :completed (:status result)))
        (is (= "one-shot literal" (:text result)))))))
