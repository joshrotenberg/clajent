(ns clajent.session-observation-test
  (:require [clajent.process-test :as proc]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [clojure.string :as str]
            [clajent.turn-request-test :as fixtures]
            [clajent.session-result-test :as result-fixture]
            [clajent.session-turn-test :as turns]
            [clajent.session-control-test :as controls]
            [clajent.session-test :as support]
            [clajent.codex-connection-test :as cc]
            [clajent.internal.claude-duplex :as duplex]
            [clajent.internal.codex-connection :as connection]
            [clajent.internal.owned-stdio :as stdio]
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
(defn collect!
  ([turn] (collect! turn 128))
  ([turn guard]
   (loop [frames []]
    (when (> (count frames) guard) (throw (ex-info "Fixture drain guard" {})))
    (let [r (session/next-observation! turn 0)]
      (if (= :observed (:status r)) (recur (conj frames (get-in r [:native :frame]))) frames)))))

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

;; The side budget, plus the Claude init held from startup.
(defn- side-queue-size [provider] (+ 64 (if (= provider :claude) 1 0)))

(deftest native-side-overflow-stays-failed-and-retained-buffer-remains-bounded
  (doseq [provider [:claude :codex]]
    (fixtures/with-session [h conn cwd provider {"managed" true "turn_cases" [{"mode" "side-flood"}]} false]
      (let [[turn native] (start-captured! provider h) result (session/await-turn turn 3000)
            queue-size (side-queue-size provider)]
        (is (= :failed (:status result)))
        (is (= :capacity (get-in result [:error :kind])))
        (is (= :turn-message-overflow (get-in result [:error :reason])))
        (is (= queue-size (.size (:messages native))))
        (is (= {:limit 64 :dropped-count 0 :overflow :fail} (:side-queue (session/turn-snapshot turn))))
        (is (= queue-size (count (collect! turn))))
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
              side (:side-queue (session/turn-snapshot turn))
              queue-size (side-queue-size provider)]
          (is (= :completed (:status result)))
          (is (= queue-size (.size (:messages native))))
          (is (= queue-size (count (collect! turn))))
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
      ;; The full ring, and the held init beside it.
      (is (= 257 (:idle-frames s)))
      (is (false? (get-in s [:connection :closed?]))))
    (let [[turn _] (start-captured! :claude h) result (session/await-turn turn 3000)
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

(defn- wait! [what pred]
  (loop [n 0]
    (cond (pred) true
          (> n 1000) (throw (ex-info "Condition not reached" {:waiting-for what}))
          :else (do (Thread/sleep 5) (recur (inc n))))))

(defn- flood-frames [frames]
  (filter #(or (= "fixture/flood" (get-in % [:native "type"])) (= "fixture/flood" (:method %))) frames))

;; Frames the Claude fixture sends while idle that no result or init is among: a
;; future_event and an unmatched control_response. Its init is held.
(def ^:private claude-startup-ring 2)

(deftest idle-server-requests-are-never-evicted-and-count-as-idle-frames
  (doseq [provider [:claude :codex]]
    (fixtures/with-session [h conn cwd provider {"managed" true} false]
      (case provider
        :claude (duplex/write! conn {"type" "fixture/x" "action" "requests" "count" 70})
        :codex (connection/request! conn "approval" {"count" 70}))
      (let [s (idle-snapshot! h #(= 70 (:idle-requests %)))]
        (is (= 0 (:idle-dropped s)))
        (is (>= (:idle-frames s) 70))
        (is (false? (get-in s [:connection :closed?])))))))

(deftest idle-server-requests-past-the-hard-cap-fail-the-session-clearly
  (fixtures/with-session [h conn cwd :claude {"managed" true} false]
    (duplex/write! conn {"type" "fixture/x" "action" "requests" "count" (inc stdio/idle-request-limit)})
    (wait! :closed #(:closed? @(:state conn)))
    (is (= {:kind :capacity :reason :idle-request-overflow}
           (select-keys (:close-error @(:state conn)) [:kind :reason])))
    (is (= :idle-request-overflow (get-in (session/snapshot h) [:connection :close-error :reason])))))

(deftest idle-server-requests-reach-the-next-turn-first-and-can-be-answered
  (fixtures/with-session [h conn cwd :claude {"managed" true "turn_cases" [{"mode" "controlled"}]} false]
    (duplex/write! conn {"type" "fixture/x" "action" "requests" "count" 3})
    (idle-snapshot! h #(= 3 (:idle-requests %)))
    (let [[turn _] (start-captured! :claude h)]
      (proc/wait-file! cwd "controlled-ready")
      ;; controlled-ready means the fixture wrote its frames, not that the turn
      ;; has taken every handed-over request.
      (wait! :handed-over #(= 3 (count (:requests (session/pending-callbacks turn)))))
      (is (= ["idle-request-0" "idle-request-1" "idle-request-2"]
             (mapv :request-id (:requests (session/pending-callbacks turn)))))
      (is (= ["idle-request-0" "idle-request-1" "idle-request-2"]
             (mapv :id (take 3 (collect! turn)))))
      (is (= :written (:status (session/await-control
                                 (session/respond-callback! turn "idle-request-1" {:behavior "allow"}) 2000))))
      (is (= ["idle-request-0" "idle-request-2"]
             (mapv :request-id (:requests (session/pending-callbacks turn)))))
      (spit (io/file cwd "finish-turn") "")
      (is (= :completed (:status (session/await-turn turn 3000))))
      (is (= claude-startup-ring (:idle-frames (session/snapshot h)))))))

(deftest codex-idle-server-requests-reach-the-next-turn-ahead-of-ordinary-frames
  (fixtures/with-session [h conn cwd :codex {"managed" true} false]
    (connection/request! conn "approval" {"count" 70})
    (idle-snapshot! h #(= 70 (:idle-requests %)))
    (let [before (:idle-frames (session/snapshot h))
          [turn _] (start-captured! :codex h)
          result (session/await-turn turn 3000)
          ;; 70 handed-over requests, then settlement reports (best-effort, side queue bound).
          frames (collect! turn 256)
          ids (mapv #(str "approval-" (inc %)) (range 70))
          reports (filter #(contains? % :response) (drop 70 frames))
          answers (fn [] (keep #(when-not (contains? % "method") (get % "id")) (cc/seen cwd)))]
      (is (= :completed (:status result)))
      (is (= ids (mapv :id (take 70 frames))))
      (is (every? stdio/server-request? (take 70 frames)))
      (is (every? #(= {"decision" "decline"} (get-in % [:response "result"])) reports))
      (is (apply distinct? (map :id reports)))
      ;; Typed approvals that arrived idle are answered once each, by the settlement sweep.
      (wait! :answers #(<= 70 (count (answers))))
      (Thread/sleep 100)
      (is (= (sort ids) (sort (answers))))
      ;; The echoes of those answers are the only frames added to the idle buffer.
      (idle-snapshot! h #(<= (- before 70) (:idle-frames %)))
      (is (<= (- before 70) (:idle-frames (session/snapshot h)) before))
      (is (false? (get-in (session/snapshot h) [:connection :closed?]))))))

(deftest idle-init-and-latest-result-survive-a-flood-of-root-results
  (fixtures/with-session [h conn cwd :claude {"managed" true "turn_cases" [{"repeat_previous" true}]} false]
    (duplex/write! conn {"type" "fixture/x" "action" "results" "count" 20})
    (let [s (idle-snapshot! h #(>= (:idle-dropped %) 19))]
      ;; The ring holds the other frames; the init and the latest result are held beside it.
      (is (= (+ claude-startup-ring 2) (:idle-frames s)))
      (is (false? (get-in s [:connection :closed?]))))
    (let [[turn _] (start-captured! :claude h)
          result (session/await-turn turn 3000)]
      (is (= :completed (:status result)))
      (is (= "Final managed answer" (:answer result)))
      (is (= claude-startup-ring (:idle-frames (session/snapshot h))))
      (is (= "synthetic-session" (get-in (session/snapshot h) [:identity :observed :id]))))))

(deftest frames-racing-the-claim-and-release-reach-the-claude-turn-exactly-once
  (fixtures/with-session [h conn cwd :claude {"managed" true "turn_cases" [{"post_result_flood" 10}]} false]
    (let [claim stdio/claim-messages! at-result (promise) gate (promise) poll stdio/next-message!]
      (with-redefs [stdio/claim-messages!
                    (fn [c owner]
                      ;; Ten frames arrive just before the claim, ten just after it.
                      (duplex/write! c {"type" "fixture/x" "action" "flood" "count" 10})
                      (wait! :before-claim #(= (+ claude-startup-ring 1 10) (:idle-frames (stdio/idle-snapshot c))))
                      (claim c owner)
                      (stdio/send! c {"type" "fixture/x" "action" "flood" "count" 10} nil)
                      (wait! :after-claim #(= 10 (.size ^java.util.concurrent.ArrayBlockingQueue (:messages c))))
                      (wait! :settled #(empty? (stdio/pending-written c))))
                    ;; The turn holds the connection, done polling, when ten more arrive.
                    stdio/next-message!
                    (fn [& args]
                      (let [frame (apply poll args)]
                        (when (and frame (= "result" (get-in frame [:native "type"]))
                                   (= "terminal-1" (get-in frame [:native "uuid"])))
                          (deliver at-result true)
                          @gate)
                        frame))]
        (let [[turn _] (start-captured! :claude h)]
          (proc/wait-file! cwd "post-result")
          @at-result
          (spit (io/file cwd "post-result-release") "")
          (wait! :after-result #(= 10 (.size ^java.util.concurrent.ArrayBlockingQueue (:messages conn))))
          (deliver gate true)
          (is (= :completed (:status (session/await-turn turn 3000))))
          ;; Frames after the claim went to the turn; frames before and after the turn stayed idle.
          (is (= 10 (count (flood-frames (collect! turn)))))
          (let [s (idle-snapshot! h #(= (+ claude-startup-ring 20) (:idle-frames %)))]
            (is (= 0 (:idle-dropped s)))
            (is (zero? (.size ^java.util.concurrent.ArrayBlockingQueue (:messages conn))))))))))

(deftest frames-racing-the-claim-and-release-reach-the-codex-turn-exactly-once
  (fixtures/with-session [h conn cwd :codex {"managed" true "turn_cases" [{"post_terminal_flood" 10}]} false]
    (let [startup (:idle-frames (session/snapshot h))
          thread-id (:id (.-thread ^clajent.internal.session.OwnedSession h))
          claim connection/claim-messages! at-terminal (promise) gate (promise) poll connection/next-message!]
      (with-redefs [connection/claim-messages!
                    (fn [c owner]
                      (connection/request! c "burst" {"count" 10})
                      (wait! :before-claim #(= (+ startup 10) (:idle-frames (stdio/idle-snapshot c))))
                      (claim c owner)
                      (connection/request! c "burst" {"count" 10})
                      (wait! :after-claim #(= 10 (.size ^java.util.concurrent.ArrayBlockingQueue (:messages c)))))
                    connection/next-message!
                    (fn [& args]
                      (let [frame (apply poll args)]
                        ;; The fixture also sends a completion of this turn ID for a foreign thread.
                        (when (and frame (= "turn/completed" (:method frame))
                                   (= "turn-1" (get-in frame [:params "turn" "id"]))
                                   (= thread-id (get-in frame [:params "threadId"])))
                          (deliver at-terminal true)
                          @gate)
                        frame))]
        (let [[turn _] (start-captured! :codex h)]
          (proc/wait-file! cwd "post-terminal")
          @at-terminal
          (spit (io/file cwd "post-terminal-release") "")
          (wait! :after-terminal #(= 10 (.size ^java.util.concurrent.ArrayBlockingQueue (:messages conn))))
          (deliver gate true)
          (is (= :completed (:status (session/await-turn turn 3000))))
          (is (= 10 (count (flood-frames (collect! turn)))))
          (let [s (idle-snapshot! h #(= (+ startup 20) (:idle-frames %)))]
            (is (= 0 (:idle-dropped s)))
            (is (zero? (.size ^java.util.concurrent.ArrayBlockingQueue (:messages conn))))))))))

(deftest codex-flood-during-initialization-and-thread-creation-keeps-the-session-and-the-first-ack
  (fixtures/with-session [h conn cwd :codex {"managed" true "init_flood" 150 "thread_flood" 150} false]
    (let [s (session/snapshot h)]
      (is (false? (get-in s [:connection :closed?])))
      (is (= :ready (get-in s [:connection :phase])))
      (is (>= (+ (:idle-frames s) (:idle-dropped s)) 300))
      (is (zero? (.size ^java.util.concurrent.ArrayBlockingQueue (:messages conn)))))
    (let [[turn _] (start-captured! :codex h)
          result (session/await-turn turn 3000)
          ack (deref (get-in (session/turn-signals turn) [:native :start-ack]) 1000 nil)]
      (is (= :completed (:status result)))
      (is (= :ok (:status ack)))
      (is (= "turn-1" (get-in ack [:result "turn" "id"]))))))

(deftest every-idle-result-is-remembered-so-a-replay-of-an-evicted-one-is-not-the-answer
  (fixtures/with-session [h conn cwd :claude
                          {"managed" true
                           "turn_cases" [{"extra_events" [{"type" "result" "session_id" "synthetic-session"
                                                           "subtype" "success" "is_error" false
                                                           "uuid" "idle-result-0" "result" "IDLE RESULT"}]}]} false]
    (duplex/write! conn {"type" "fixture/x" "action" "results" "count" 2})
    ;; A is evicted from the held slot by B, but its UUID is still remembered.
    (idle-snapshot! h #(>= (:idle-dropped %) 1))
    (let [[turn _] (start-captured! :claude h) result (session/await-turn turn 3000)]
      (is (= :completed (:status result)))
      (is (= "Final managed answer" (:answer result))))))

(deftest a-request-between-claim-and-admission-becomes-a-pending-callback
  (fixtures/with-session [h conn cwd :claude {"managed" true "turn_cases" [{"mode" "controlled"}]} false]
    (let [claim stdio/claim-messages!]
      (with-redefs [stdio/claim-messages!
                    (fn [c owner]
                      (claim c owner)
                      ;; The request lands after the claim and before the prompt is admitted.
                      (stdio/send! c {"type" "fixture/x" "action" "requests" "count" 1} nil)
                      (wait! :after-claim #(= 1 (.size ^java.util.concurrent.ArrayBlockingQueue (:messages c))))
                      (wait! :settled #(empty? (stdio/pending-written c))))]
        (let [[turn _] (start-captured! :claude h)]
          (proc/wait-file! cwd "controlled-ready")
          (wait! :pending #(= ["idle-request-0"] (mapv :request-id (:requests (session/pending-callbacks turn)))))
          (is (= :written (:status (session/await-control
                                     (session/respond-callback! turn "idle-request-0" {:behavior "allow"}) 2000))))
          (spit (io/file cwd "finish-turn") "")
          (is (= :completed (:status (session/await-turn turn 3000)))))))))

(deftest a-turn-can-answer-more-idle-permissions-than-the-usual-limit
  (fixtures/with-session [h conn cwd :claude {"managed" true "turn_cases" [{"mode" "controlled"}]} false]
    (duplex/write! conn {"type" "fixture/x" "action" "requests" "count" 70})
    (idle-snapshot! h #(= 70 (:idle-requests %)))
    (let [[turn _] (start-captured! :claude h)]
      (proc/wait-file! cwd "controlled-ready")
      (wait! :pending #(= 70 (count (:requests (session/pending-callbacks turn)))))
      (doseq [n (range 70)]
        ;; The fixture echoes each answer as a side frame; drain so the side queue keeps up.
        (collect! turn)
        (is (= :written (:status (session/await-control
                                   (session/respond-callback! turn (str "idle-request-" n) {:behavior "allow"}) 2000)))))
      (spit (io/file cwd "finish-turn") "")
      (let [result (session/await-turn turn 3000)]
        (is (= [:completed nil] [(:status result) (:error result)]))))))

(defn- claim-window-flood-result [n]
  ;; A held init plus n frames queued between claim and admission, then the fixture's
  ;; own four side frames: the turn queue holds 64 + the one held frame, so n = 61 fits.
  (fixtures/with-session [h conn cwd :claude {"managed" true} false]
    (let [claim stdio/claim-messages!]
      (with-redefs [stdio/claim-messages!
                    (fn [c owner]
                      (claim c owner)
                      (stdio/send! c {"type" "fixture/x" "action" "flood" "count" n} nil)
                      ;; Count only the flood: under load another frame can land in the
                      ;; queue too, and a size check can step past n between two polls.
                      (wait! :after-claim #(= n (count (flood-frames (seq (:messages c))))))
                      (wait! :settled #(empty? (stdio/pending-written c))))]
        (let [[turn _] (start-captured! :claude h)]
          (session/await-turn turn 3000))))))

(deftest held-frames-count-toward-the-next-turns-queue-capacity
  (is (= :completed (:status (claim-window-flood-result 61))))
  (is (= :failed (:status (claim-window-flood-result 62)))))
