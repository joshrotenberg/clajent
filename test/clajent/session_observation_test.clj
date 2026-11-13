(ns clajent.session-observation-test
  (:require [clajent.process-test]
            [clojure.test :refer [deftest is]]
            [clojure.string :as str]
            [clajent.turn-request-test :as fixtures]
            [clajent.session-result-test :as result-fixture]
            [clajent.session-turn-test :as turns]
            [clajent.session-control-test :as controls]
            [clajent.session-test :as support]
            [clajent.internal.claude-duplex :as duplex]
            [clajent.internal.codex-connection :as connection]
            [clajent.internal.session :as session]
            [clajent.internal.session-data :as data]
            [clajent.internal.claude-turn :as claude]
            [clajent.internal.codex-turn :as codex]))

(defn start-captured! [provider h]
  (let [start (case provider :claude claude/start! :codex codex/start!) captured (atom nil)
        capture (fn [& args] (let [op (apply start args)] (reset! captured op) op))
        turn (with-redefs [claude/start! (if (= provider :claude) capture claude/start!)
                          codex/start! (if (= provider :codex) capture codex/start!)]
               (session/start-turn! h {:prompt "fixture observations"}))]
    [turn @captured]))
(defn collect! [turn]
  (loop [frames []]
    (when (> (count frames) 128) (throw (ex-info "Fixture drain guard" {})))
    (let [r (session/next-observation! turn 0)]
      (if (= :observed (:status r)) (recur (conj frames (get-in r [:native :frame]))) frames))))

(deftest one-selected-native-poll-keeps-frame-identity-FIFO-and-root-separate
  (doseq [provider [:claude :codex]]
    (fixtures/with-session [h conn cwd provider {"managed" true} false]
      (let [[turn native] (start-captured! provider h) root (session/await-turn turn 2000)
            q (:messages native) queued (vec q) head (.peek q)
            poll (case provider :claude claude/next-message! :codex codex/next-message!) calls (atom [])
            capture (fn [op wait-ms] (swap! calls conj [op wait-ms]) (poll op wait-ms))
            observed (result-fixture/no-new-effects
                       (with-redefs [claude/next-message! (if (= provider :claude) capture (fn [& _] (throw (AssertionError. "Wrong provider"))))
                                     codex/next-message! (if (= provider :codex) capture (fn [& _] (throw (AssertionError. "Wrong provider"))))]
                         (session/next-observation! turn 0)))]
        (is (= :completed (:status root)))
        (is (seq queued))
        (is (= 1 (count @calls)))
        (is (identical? native (ffirst @calls)))
        (is (= 0 (second (first @calls))))
        (is (= :observed (:status observed)))
        (is (= :managed-side (:source observed)))
        (is (= provider (:provider observed)))
        (is (= (:connection-id @(:state conn)) (:connection-id observed)))
        (is (identical? head (get-in observed [:native :frame])))
        (is (= (dec (count queued)) (.size q)))
        (is (= (vec (rest queued)) (collect! turn)))
        (is (= {:provider provider :transport (case provider :claude :claude-duplex :codex :codex-app-server)
                :connection-id (:connection-id observed) :source :managed-side :status :empty}
               (session/next-observation! turn 1)))
        (is (= root (session/await-turn turn 1)))
        (is (nil? ((data/checker data/side-observation) observed)))
        ;; Unrelated/child terminals remain side data, never a second completed root.
        (is (some #(if (= provider :claude) (= "FOREIGN RESULT" (get-in % [:native "result"]))
                       (= "other-turn" (get-in % [:params "turn" "id"]))) queued))
        (is (not (contains? observed :answer)))
        (is (= 1 (count (turns/inputs provider cwd))))))))

(deftest historical-queue-remains-readable-during-reuse-and-after-close
  (doseq [provider [:claude :codex]]
    (fixtures/with-session [h conn cwd provider {"managed" true "turn_cases" [{} {"mode" "gated"}]} false]
      (let [[old native-old] (start-captured! provider h) root (session/await-turn old 2000)
            head (.peek (:messages native-old)) [new native-new] (start-captured! provider h)]
        (clajent.process-test/wait-file! cwd "turn-ready")
        (let [owner (:owner @(:consumer conn))]
          (result-fixture/no-new-effects
            (is (identical? head (get-in (session/next-observation! old 0) [:native :frame]))))
          (is (identical? owner (:owner @(:consumer conn))))
          (is (identical? (:owner native-new) owner)))
        (is (= :pending (:status (session/await-turn new 1))))
        (is (= root (session/await-turn old 1)))
        (session/close! h)
        (is (= :closed (:status (session/await-turn new 2000))))
        (is (seq (collect! old)))
        (collect! new)
        (is (= :empty (:status (session/next-observation! old 0))))
        (is (= :empty (:status (session/next-observation! new 1))))
        (is (= 2 (count (turns/inputs provider cwd))))))))

(deftest observing-deferred-native-requests-does-not-answer-or-grant-them
  (doseq [provider [:claude :codex]]
    (let [requests (case provider
                     :claude {"mode" "controlled" "permissions" [{"id" "callback" "input" {"literal" [false nil "λ"]}}]}
                     :codex {"mode" "controlled" "approvals" [{"id" "callback" "params" {"literal" [false nil "λ"]}}]})]
      (fixtures/with-session [h conn cwd provider {"managed" true "turn_cases" [requests]} false]
        (let [[turn native] (start-captured! provider h)
              snapshot (case provider :claude claude/snapshot :codex codex/snapshot)
              key (case provider :claude :permissions :codex :approvals)]
          (loop [n 0]
            (when-not (pos? (get-in (snapshot native) [key :pending-count]))
              (when (> n 400) (throw (ex-info "Pending callback did not arrive" {})))
              (Thread/sleep 5) (recur (inc n))))
          (let [before (get (snapshot native) key)
                frames (result-fixture/no-new-effects (collect! turn))
                request (first (filter #(= "callback" (:id %)) frames))]
            (is (map? request))
            (is (= [false nil "λ"] (case provider
                                     :claude (get-in request [:native "request" "input" "literal"])
                                     :codex (get-in request [:params "literal"]))))
            (is (= before (get (snapshot native) key)))
            (is (= :pending (:status (session/await-turn turn 1))))
            (is (= 1 (count (turns/inputs provider cwd)))))
          (controls/finish! provider conn cwd)
          (is (= :completed (:status (session/await-turn turn 2000)))))))))

(deftest native-side-overflow-stays-failed-and-retained-buffer-remains-bounded
  (doseq [provider [:claude :codex]]
    (fixtures/with-session [h conn cwd provider {"managed" true "turn_cases" [{"mode" "side-flood"}]} false]
      (let [[turn native] (start-captured! provider h) result (session/await-turn turn 3000)]
        (is (= :failed (:status result)))
        (is (= :capacity (get-in result [:error :kind])))
        (is (= :turn-message-overflow (get-in result [:error :reason])))
        (is (= 64 (.size (:messages native))))
        (is (= {:limit 64 :dropped-count 0 :overflow :fail} (:side-queue (session/turn-snapshot turn))))
        (is (= 64 (count (collect! turn))))
        (is (= :empty (:status (session/next-observation! turn 0))))
        (is (= result (session/await-turn turn 1)))
        (is (= :closed (:status (session/close! h))))))))

(deftest invalid-poll-budgets-and-wrong-handles-never-reach-native-poll
  (doseq [turn [nil {} {:native {:frame {}}}]]
    (is (= [:turn] (:path (turns/error #(session/next-observation! turn 0))))))
  (fixtures/with-session [h conn cwd :codex {} false]
    (let [[turn _] (start-captured! :codex h)]
      (session/await-turn turn 2000)
      (with-redefs [codex/next-message! (fn [& _] (throw (AssertionError. "No invalid poll")))]
        (doseq [budget [nil false -1 1.5 (inc (bigint Integer/MAX_VALUE))]]
          (is (= {:kind :invalid-input :path [:timeout-ms] :reason :invalid-value}
                 (turns/error #(session/next-observation! turn budget)))))))))

(deftest unknown-native-data-retains-exact-values-but-not-resource-objects
  (fixtures/with-session [h conn cwd :codex {} false]
    (let [[turn _] (start-captured! :codex h)
          frame {:type :future-frame :native {"opaque" [false nil "\u0000λ\n"]} :future {:extra "literal"}}]
      (session/await-turn turn 2000)
      (with-redefs [codex/next-message! (fn [& _] frame)]
        (is (identical? frame (get-in (session/next-observation! turn 0) [:native :frame]))))
      (doseq [bad [false "not-frame" (atom {}) {:native {"resource" h}}]]
        (with-redefs [codex/next-message! (fn [& _] bad)]
          (let [e (turns/error #(session/next-observation! turn 0))]
            (is (= :contract (:kind e)))
            (is (< (count (pr-str e)) 180)))))
      (let [secret (apply str (repeat 10000 "private"))
            e (with-redefs [codex/next-message! (fn [& _] (throw (ex-info secret {:kind :rpc :message secret :resource h})))]
                (turns/error #(session/next-observation! turn 0)))]
        (is (= :side-observation (:stage e)))
        (is (= :unknown (:observation-effects e)))
        (is (not (str/includes? (pr-str e) secret))))
      (try
        (let [e (with-redefs [codex/next-message! (fn [& _] (throw (InterruptedException. "private")))]
                  (turns/error #(session/next-observation! turn 0)))
              interrupted? (.isInterrupted (Thread/currentThread))]
          (is (= :observation-interrupted (:reason e)))
          (is interrupted?))
        (finally (Thread/interrupted))))))

(defmacro with-side-overflow [policy & body]
  `(with-redefs [support/opening (let [f# support/opening] (fn [& args#] (assoc (apply f# args#) :side-overflow ~policy)))]
     ~@body))

(deftest side-overflow-drop-survives-a-flood-and-counts-what-it-dropped
  (doseq [provider [:claude :codex]]
    (with-side-overflow :drop
      (fixtures/with-session [h conn cwd provider {"managed" true "turn_cases" [{"mode" "side-flood"}]} false]
        (let [[turn native] (start-captured! provider h) result (session/await-turn turn 3000)
              side (:side-queue (session/turn-snapshot turn))]
          (is (= :completed (:status result)))
          (is (= 64 (.size (:messages native))))
          (is (= 64 (count (collect! turn))))
          (is (= {:limit 64 :overflow :drop} (select-keys side [:limit :overflow])))
          (is (>= (:dropped-count side) 6))
          (is (false? (get-in (session/snapshot h) [:connection :closed?]))))))))

(deftest side-overflow-drop-still-fails-the-turn-for-a-server-request
  (with-side-overflow :drop
    (fixtures/with-session [h conn cwd :claude {"managed" true
                                                "turn_cases" [{"mode" "controlled"
                                                               "extra_events" (vec (repeat 70 {"type" "future_event"}))
                                                               "permissions" [{"id" "needs-answer"}]}]} false]
      (let [[turn _] (start-captured! :claude h) result (session/await-turn turn 3000)]
        (is (= :failed (:status result)))
        (is (= :turn-message-overflow (get-in result [:error :reason])))))))

(deftest invalid-side-overflow-is-rejected-before-launch
  (is (= {:kind :invalid-input :path [:side-overflow] :reason :invalid-value}
         (turns/error #(session/open! (assoc (support/opening :claude "/") :side-overflow :block) 1000)))))

(defn- idle-snapshot! [h pred]
  (loop [n 0]
    (let [s (session/snapshot h)]
      (cond (pred s) s
            (> n 600) (throw (ex-info "Idle frames did not arrive" {:snapshot s}))
            :else (do (Thread/sleep 5) (recur (inc n)))))))

(deftest idle-session-drains-frames-into-a-counted-buffer-instead-of-closing
  (doseq [provider [:claude :codex]]
    (fixtures/with-session [h conn cwd provider {"managed" true} false]
      (case provider
        :claude (duplex/write! conn {"type" "fixture/flood" "action" "flood"})
        :codex (connection/request! conn "flood" {}))
      (let [s (idle-snapshot! h #(>= (:idle-frames %) 100))]
        (is (= 0 (:idle-dropped s)))
        (is (= 0 (:idle-requests s)))
        (is (false? (get-in s [:connection :closed?])))
        (is (= :ready (get-in s [:connection :phase])))
        (is (zero? (.size (:messages conn))))))))

(deftest idle-buffer-is-bounded-and-leaves-the-next-turn-its-own-budget
  (fixtures/with-session [h conn cwd :claude {"managed" true} false]
    (dotimes [_ 3] (duplex/write! conn {"type" "fixture/flood" "action" "flood"}))
    (let [s (idle-snapshot! h #(>= (:idle-dropped %) 44))]
      (is (= 256 (:idle-frames s)))
      (is (false? (get-in s [:connection :closed?]))))
    (let [[turn native] (start-captured! :claude h) result (session/await-turn turn 3000)
          after (session/snapshot h)]
      (is (= :completed (:status result)))
      (is (= 256 (:idle-frames after)))
      (is (= 0 (:dropped-count (:side-queue (session/turn-snapshot turn)))))
      (is (not-any? #(= "fixture/flood" (get-in % [:native "type"])) (collect! turn))))))

(deftest idle-server-requests-are-reported-not-dropped-silently
  (fixtures/with-session [h conn cwd :codex {"managed" true} false]
    (connection/request! conn "approval" {})
    (let [s (idle-snapshot! h #(= 1 (:idle-requests %)))]
      (is (pos? (:idle-frames s)))
      (is (= 0 (:idle-dropped s)))
      (is (false? (get-in s [:connection :closed?]))))))
