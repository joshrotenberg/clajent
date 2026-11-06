(ns clajent.session-queue-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clajent.session :as session]
            [clajent.internal.claude-duplex :as claude]
            [clajent.internal.codex-connection :as codex]
            [clajent.internal.session :as managed]
            [clajent.internal.session-data :as data]
            [clajent.session-test :as opening]
            [clajent.session-control-test :as controls]
            [clajent.session-turn-test :as turns]
            [clajent.turn-request-test :as no-effects]
            [clajent.process-test :as fixture]))

;; conn, when given, binds the native connection.
(defmacro with-queue [[handle cwd provider limit settings conn] & body]
  `(fixture/with-fixture [~cwd ~settings]
     (let [provider# ~provider limit# ~limit captured# (atom nil)
           native-open# (case provider# :claude claude/open! :codex codex/open!)
           req# (cond-> (opening/opening provider# ~cwd) (some? limit#) (assoc :follow-up-limit limit#))
           _# (.setExecutable (io/file (:binary req#)) true)
           capture# (fn [opts#] (let [conn# (native-open# opts#)] (reset! captured# conn#) conn#))
           opened# (with-redefs [claude/open! (if (= :claude provider#) capture# claude/open!)
                                 codex/open! (if (= :codex provider#) capture# codex/open!)]
                     (session/open! req# 5000))
           ~handle (:handle opened#)
           ~(or conn (gensym "conn")) @captured#]
       (try
         (is (= :opened (:status opened#)) opened#)
         (fixture/wait-ready! ~cwd)
         ;; Native replies can precede the writer's local bookkeeping; settle it first.
         (loop [n# 0]
           (when (seq (:pending-writes @(:state @captured#)))
             (when (> n# 400) (throw (ex-info "Fixture writes did not settle" {})))
             (Thread/sleep 5) (recur (inc n#))))
         ~@body
         (finally (when ~handle (session/close! ~handle)))))))

(defn prompts [provider cwd]
  (mapv #(case provider :claude (get-in % ["message" "content"]) :codex (get-in % ["params" "input" 0 "text"]))
        (turns/inputs provider cwd)))
(defn transport [provider] (case provider :claude :claude-duplex :codex :codex-app-server))

(deftest follow-up-limit-is-checked-opening-intent
  (doseq [provider [:claude :codex]]
    (let [base (assoc (opening/opening provider "/tmp") :binary "never-launched")]
      (no-effects/no-turn-effects
        (doseq [limit [0 1 data/follow-up-limit-max]]
          (let [req (assoc base :follow-up-limit limit)]
            (is (identical? req (:request (session/plan req))))))
        (doseq [limit [-1 (inc data/follow-up-limit-max) 1.5 nil "2" true]]
          (is (= {:kind :invalid-input :path [:follow-up-limit] :reason :invalid-value}
                 (opening/error #(session/plan (assoc base :follow-up-limit limit))))))))))

(deftest without-a-limit-a-busy-session-refuses-as-before
  (doseq [provider [:claude :codex] limit [nil 0]]
    (with-queue [h cwd provider limit {"managed" true "turn_cases" [{"mode" "gated"} {}]}]
      (is (= {:limit 0 :queued 0} (:queue (session/snapshot h))))
      (let [running (session/start-turn! h {:prompt "first"})]
        (fixture/wait-file! cwd "turn-ready")
        (is (= :busy (:kind (turns/error #(session/start-turn! h {:prompt "overlap"})))))
        (is (= {:limit 0 :queued 0} (:queue (session/snapshot h))))
        (is (= {:status :not-queued} (session/cancel-turn! running)))
        (spit (io/file cwd "turn-release") "")
        (is (= :completed (:status (session/await-turn running 2000))))
        (is (= ["first"] (prompts provider cwd)))))))

(deftest queued-follow-ups-start-in-order-once-the-turn-ahead-settles
  (doseq [provider [:claude :codex]]
    (with-queue [h cwd provider 2 {"managed" true "turn_cases" [{"mode" "gated"} {"text" "second answer"}
                                                                {"text" "third answer"}]}]
      (let [first-turn (session/start-turn! h {:prompt "first"})
            _ (fixture/wait-file! cwd "turn-ready")
            second-turn (session/start-turn! h {:prompt "second"})
            third-turn (session/start-turn! h {:prompt "third"})]
        (is (= {:kind :busy :path [:session] :reason :queue-full :limit 2}
               (turns/error #(session/start-turn! h {:prompt "fourth"}))))
        (is (= ["first"] (prompts provider cwd)))
        (is (= {:limit 2 :queued 2} (:queue (session/snapshot h))))
        (let [view (session/turn-snapshot second-turn)]
          (is (= [:local-queue :queued 0 false]
                 [(:source view) (:phase view) (:queue-position view) (:result-realized? view)]))
          (is (= {:status :unknown} (get-in view [:identity :observed]))))
        (is (= 1 (:queue-position (session/turn-snapshot third-turn))))
        (is (= {:status :pending :wait-status :expired :provider provider :transport (transport provider)}
               (session/await-turn second-turn 10)))
        (is (= :empty (:status (session/next-observation! second-turn 0))))
        (doseq [call [#(session/turn-signals second-turn) #(session/interrupt! second-turn)]]
          (is (= {:kind :busy :path [:turn] :reason :turn-queued} (turns/error call))))
        (is (= ["first"] (prompts provider cwd)))
        (spit (io/file cwd "turn-release") "")
        (let [results (mapv #(session/await-turn % 2000) [first-turn second-turn third-turn])]
          (is (= [:completed :completed :completed] (mapv :status results)))
          (is (= ["second answer" "third answer"] (mapv :answer (rest results))))
          (is (every? #(nil? ((data/checker data/turn-result) %)) results))
          (if (= provider :claude)
            (is (= [0 1 2] (mapv #(get-in % [:identity :local-turn-index]) results)))
            (is (= ["turn-1" "turn-2" "turn-3"] (mapv #(get-in % [:identity :native-turn-id :id]) results)))))
        (is (= ["first" "second" "third"] (prompts provider cwd)))
        (is (= {:limit 2 :queued 0} (:queue (session/snapshot h))))
        (let [view (session/turn-snapshot second-turn)]
          (is (= [:local-native-state :completed] [(:source view) (:phase view)]))
          (is (not (contains? view :queue-position))))
        (is (realized? (get-in (session/turn-signals second-turn) [:native :result])))
        (is (= {:status :not-queued} (session/cancel-turn! second-turn)))
        ;; An idle session starts the next turn directly again.
        (let [direct (session/start-turn! h {:prompt "fourth"})]
          (is (= :local-native-state (:source (session/turn-snapshot direct))))
          (is (= :completed (:status (session/await-turn direct 2000))))
          (is (= ["first" "second" "third" "fourth"] (prompts provider cwd))))))))

(deftest cancelled-and-closed-follow-ups-never-start
  (doseq [provider [:claude :codex]]
    (with-queue [h cwd provider 3 {"managed" true "turn_cases" [{"mode" "gated"} {}]}]
      (let [running (session/start-turn! h {:prompt "first"})
            _ (fixture/wait-file! cwd "turn-ready")
            [kept cancelled last-turn] (mapv #(session/start-turn! h {:prompt %}) ["kept" "cancelled" "last"])
            not-started (fn [reason]
                          {:provider provider :transport (transport provider) :status :not-started
                           :identity {:observed {:status :unknown} :native-turn-id {:status :unknown}
                                      :local-turn-index nil}
                           :answer nil :partial-text ""
                           :error {:kind :cancelled :reason reason :transport (transport provider)}})]
        (is (= {:status :cancelled} (session/cancel-turn! cancelled)))
        (is (= {:status :not-queued} (session/cancel-turn! cancelled)))
        (is (= (not-started :queue-cancelled) (session/await-turn cancelled 1)))
        (let [view (session/turn-snapshot cancelled)]
          (is (= [:not-started true nil] [(:phase view) (:result-realized? view) (:queue-position view)]))
          (is (= :queue-cancelled (get-in view [:error :reason]))))
        (is (= {:kind :invalid-input :path [:turn] :reason :turn-not-started}
               (turns/error #(session/turn-signals cancelled))))
        (is (= 1 (:queue-position (session/turn-snapshot last-turn))))
        (is (= {:limit 3 :queued 2} (:queue (session/snapshot h))))
        (is (= :closed (:status (session/close! h))))
        (doseq [turn [kept last-turn]]
          (is (= (not-started :session-closed) (session/await-turn turn 1000)))
          (is (= :not-started (:phase (session/turn-snapshot turn)))))
        (is (= :closed (:status (session/await-turn running 2000))))
        (is (= {:limit 3 :queued 0} (:queue (session/snapshot h))))
        (is (= :connection-not-ready (:reason (turns/error #(session/start-turn! h {:prompt "late"})))))
        (is (= ["first"] (prompts provider cwd)))))))

(deftest a-concurrent-close-returns-after-queued-turns-settle
  (doseq [provider [:claude :codex]]
    (with-queue [h cwd provider 1 {"managed" true "turn_cases" [{"mode" "gated"} {}]}]
      (let [running (session/start-turn! h {:prompt "first"})
            _ (fixture/wait-file! cwd "turn-ready")
            queued (session/start-turn! h {:prompt "queued"})
            settle @#'managed/settle-entry! entered (promise) second-returned (promise)]
        (with-redefs-fn {#'managed/settle-entry!
                         (fn [entry reason]
                           (deliver entered true)
                           ;; Give a second close! room to return before this settles.
                           (deref second-returned 500 nil)
                           (settle entry reason))}
          (fn []
            (let [first-close (future (session/close! h))
                  _ (is (true? (deref entered 2000 ::stuck)))
                  second-close (future (let [cleanup (session/close! h)
                                             settled (:status (session/await-turn queued 1))]
                                         (deliver second-returned true)
                                         [(:status cleanup) settled]))]
              (is (= [:closed :not-started] (deref second-close 5000 ::stuck)))
              (is (= :closed (:status (deref first-close 5000 ::stuck)))))))
        (is (= :session-closed (get-in (session/await-turn queued 1) [:error :reason])))
        (is (= :closed (:status (session/await-turn running 2000))))
        (is (= ["first"] (prompts provider cwd)))))))

(deftest a-refused-follow-up-settles-without-holding-up-the-queue
  (doseq [provider [:claude :codex]]
    (with-queue [h cwd provider 2 {"managed" true "turn_cases" [{"mode" "gated"} {"text" "after refusal"}]}]
      (let [running (session/start-turn! h {:prompt "first"})
            _ (fixture/wait-file! cwd "turn-ready")
            ;; Frame size is a native admission check, so the oversized turn queues.
            oversized (session/start-turn! h {:prompt (apply str (repeat 1100000 "x"))})
            after (session/start-turn! h {:prompt "after"})]
        (spit (io/file cwd "turn-release") "")
        (is (= :completed (:status (session/await-turn running 2000))))
        (let [r (session/await-turn oversized 2000)]
          (is (= :not-started (:status r)))
          (is (= {:kind :invalid-input :reason :write-too-large :transport (transport provider)} (:error r)))
          (is (< (count (pr-str r)) 400)))
        (is (= "after refusal" (:answer (session/await-turn after 2000))))
        (is (= ["first" "after"] (prompts provider cwd)))))))

(deftest a-follow-up-waits-for-an-interrupt-reply-that-arrives-after-the-root
  (doseq [provider [:claude :codex]]
    (with-queue [h cwd provider 1 {"managed" true "turn_cases" [{"mode" "controlled"} {"text" "follow-up answer"}]
                                   "control_cases" [{"mode" "terminal-first"}]} conn]
      (let [[running _] (controls/start-active! provider h cwd)
            follow-up (session/start-turn! h {:prompt "follow-up"})
            ack (get-in (session/control-signals (session/interrupt! running)) [:native :acknowledgment])]
        (is (contains? #{:failed :interrupted} (:status (session/await-turn running 2000))))
        (is (= ::pending (deref ack 10 ::pending)))
        (when (= provider :claude)
          ;; Claude refuses a new turn until the interrupt reply arrives, so the follow-up waits.
          (is (= :pending (:status (session/await-turn follow-up 200))))
          (is (= :queued (:phase (session/turn-snapshot follow-up))))
          (is (= ["fixture active"] (prompts provider cwd)))
          (controls/release-ack! provider conn cwd))
        (is (= "follow-up answer" (:answer (session/await-turn follow-up 2000))))
        (when (= provider :codex) (controls/release-ack! provider conn cwd))
        (is (= :acknowledged (:status (deref ack 2000 ::stuck))))
        (is (= ["fixture active" "follow-up"] (prompts provider cwd)))))))

(deftest a-claude-follow-up-waits-for-write-bookkeeping-after-the-root
  (with-queue [h cwd :claude 1 {"managed" true "turn_cases" [{"mode" "gated"} {"text" "after the write"}]} conn]
    (let [running (session/start-turn! h {:prompt "first"})
          _ (fixture/wait-file! cwd "turn-ready")
          follow-up (session/start-turn! h {:prompt "after"})
          held (promise)
          settle! #(locking (:lock conn)
                     (swap! (:state conn) update :pending-writes dissoc ::held)
                     (deliver held {:status :written :attempted? true}))]
      ;; A raw write the writer has flushed but not yet recorded as sent.
      (locking (:lock conn)
        (swap! (:state conn) assoc-in [:pending-writes ::held] {:written held :attempted? true}))
      (try
        (spit (io/file cwd "turn-release") "")
        (is (= :completed (:status (session/await-turn running 2000))))
        (is (= :pending (:status (session/await-turn follow-up 200))))
        (is (= :queued (:phase (session/turn-snapshot follow-up))))
        (is (= ["first"] (prompts :claude cwd)))
        (settle!)
        (is (= "after the write" (:answer (session/await-turn follow-up 2000))))
        (is (= ["first" "after"] (prompts :claude cwd)))
        (finally (settle!))))))

(deftest a-claude-follow-up-after-an-unclassified-interrupt-reply-is-refused
  (with-queue [h cwd :claude 1 {"managed" true "turn_cases" [{"mode" "controlled"} {}]
                                "control_cases" [{"mode" "unknown"}]} conn]
    (let [[running _] (controls/start-active! :claude h cwd)
          follow-up (session/start-turn! h {:prompt "follow-up"})
          control (session/interrupt! running)]
      (is (= :failed (:status (deref (get-in (session/control-signals control) [:native :acknowledgment]) 2000 ::stuck))))
      (controls/finish! :claude conn cwd)
      (is (= :failed (:status (session/await-turn running 2000))))
      (is (= {:status :not-started :error {:kind :busy :reason :interrupt-uncertain :transport :claude-duplex}}
             (select-keys (session/await-turn follow-up 2000) [:status :error])))
      (is (= ["fixture active"] (prompts :claude cwd))))))

(deftest a-closing-session-admits-no-new-turn-before-cleanup
  (doseq [provider [:claude :codex] limit [nil 2]]
    (with-queue [h cwd provider limit {"managed" true}]
      (is (= :completed (:status (session/await-turn (session/start-turn! h {:prompt "first"}) 2000))))
      (let [cleanup @#'managed/cleanup! entered (promise) release (promise)]
        (with-redefs-fn {#'managed/cleanup! (fn [& args] (deliver entered true) @release (apply cleanup args))}
          (fn []
            (let [closing (future (session/close! h))]
              (try
                (is (true? (deref entered 2000 ::stuck)))
                (is (= {:kind :invalid-input :path [:session] :reason :connection-not-ready}
                       (turns/error #(session/start-turn! h {:prompt "during close"}))))
                (finally (deliver release true)))
              (is (= :closed (:status (deref closing 5000 ::stuck)))))))
        (is (= ["first"] (prompts provider cwd)))))))
