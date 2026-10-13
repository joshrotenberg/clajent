(ns lab.project-lead-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [lab.clajent-project :as live]
            [lab.project-lead :as lead]))

(def session {:provider :claude :id "persistent-lead"})
(def plan {"summary" "Two independent documents."
           "assignments" [{"task_id" "operator-guide" "provider" "claude" "instructions" "Write guide."}
                          {"task_id" "acceptance-checklist" "provider" "codex" "instructions" "Write checks."}]})
(def review {"summary" "Both documents accepted. No remaining work."
             "decisions" [{"task_id" "operator-guide" "accept" true "reason" "Guide meets acceptance."}
                          {"task_id" "acceptance-checklist" "accept" true "reason" "Checklist meets acceptance."}]})
(defn complete [data] {:status :completed :session session :data data :duration-ms 1})
(defn tmp [] (.toFile (java.nio.file.Files/createTempDirectory "lead-test-" (make-array java.nio.file.attribute.FileAttribute 0))))
(defn fixture []
  (let [calls (atom []) clock (atom 1000) dir (tmp)
        rt (lead/runtime {:state-file (.getPath (io/file dir "state.edn"))
                          :artifact-dir (.getPath (io/file dir "artifacts"))
                          :clock #(deref clock)
                          :start (fn [request options]
                                   (let [handle (promise)]
                                     (swap! calls conj {:request request :options options :handle handle}) handle))})]
    {:rt rt :calls calls :clock clock}))
(defn until [pred]
  (loop [n 300]
    (cond (pred) true (zero? n) false :else (do (Thread/sleep 10) (recur (dec n))))))
(defn wait-calls [calls n] (is (until #(>= (count @calls) n))))
(defn artifact [task] {"task_id" task "summary" "Written document." "artifact" (apply str (repeat 20 "Useful document. "))})
(defn resolve-workers! [calls]
  (doseq [{:keys [request handle]} (subvec @calls 1 3)]
    (let [id (if (.contains (:prompt request) "LEAD INSTRUCTIONS\nWrite guide.") "operator-guide" "acceptance-checklist")]
      (deliver handle (assoc (complete (artifact id)) :session {:provider (:provider request) :id (str "fresh-" id)})))))
(defn launch-workers! [rt calls]
  (lead/wake! rt)
  (wait-calls calls 1)
  (deliver (:handle (first @calls)) (complete plan))
  (wait-calls calls 3))

(deftest no-visible-ready-work-does-not-spend-a-lead-call
  (let [{:keys [rt calls]} (fixture)
        task (fn [id status size] {:id id :title id :status status
                                  :acceptance (apply str (repeat size "x"))})]
    (lead/put! rt lead/change assoc :backlog [(task "blocked-a" :blocked 7000)
                                             (task "blocked-b" :blocked 7000)
                                             (task "ready" :ready 3000)])
    (is (seq (lead/ready (lead/project @(:state rt)))))
    (is (empty? (lead/ready (lead/context @(:state rt)))))
    (lead/wake! rt)
    (is (until #(not (:active? (lead/lead rt)))))
    (is (empty? @calls))
    (is (= :attention (:phase (lead/lead rt))))
    (is (.contains (:last-error (lead/lead rt)) "No ready task fits"))))

(deftest happy-cycle-preserves-lead-and-fresh-parallel-workers
  (let [{:keys [rt calls]} (fixture)]
    (launch-workers! rt calls)
    (is (= #{:claude :codex} (set (map #(get-in % [:request :provider]) (subvec @calls 1 3)))))
    (is (every? #(nil? (get-in % [:request :session])) @calls))
    (is (until #(= 2 (count @(:handles rt)))))
    (resolve-workers! calls)
    (wait-calls calls 4)
    (is (= session (get-in @calls [3 :request :session])))
    (deliver (:handle (nth @calls 3)) (complete review))
    (is (until #(not (:active? (lead/lead rt)))))
    (is (= :caught-up (:phase (lead/lead rt))))
    (is (= session (:session (lead/lead rt))))
    (is (= #{:done} (set (map :status (:backlog (lead/project @(:state rt)))))))
    (is (every? #(and (:artifact-text %) (.isFile (io/file (:artifact-path %)))) (:items (lead/project @(:state rt)))))
    (is (= @(:state rt) (edn/read-string (slurp (:state-file rt)))))
    (is (= (live/project (live/initial-state)) (live/project @(:state rt))))
    (lead/wake! rt)
    (is (= 4 (count @calls)))
    (is (= 1 (:cycles-completed (lead/lead rt))))))

(deftest concurrent-wake-and-pause-do-not-launch-another-turn
  (let [{:keys [rt calls]} (fixture)
        replies (mapv deref [(future (lead/command! rt {:action :wake-lead}))
                            (future (lead/command! rt {:action :wake-lead}))])]
    (is (= 1 (count (filter :ok replies))))
    (wait-calls calls 1)
    (lead/pause! rt)
    (deliver (:handle (first @calls)) (complete plan))
    (is (until #(not (:active? (lead/lead rt)))))
    (is (= 1 (count @calls)))
    (is (= plan (:response-data (first (:turns (lead/project @(:state rt)))))))
    (is (= :attention (:phase (lead/lead rt))))
    (is (= session (:session (lead/lead rt))))
    (is (false? (:schedule-enabled? (lead/lead rt))))))

(deftest pause-keeps-all-started-worker-results-without-review-call
  (let [{:keys [rt calls]} (fixture)]
    (launch-workers! rt calls)
    (lead/pause! rt)
    (resolve-workers! calls)
    (is (until #(not (:active? (lead/lead rt)))))
    (is (= 3 (count @calls)))
    (is (= 2 (count (:worker-results (lead/project @(:state rt))))))
    (is (= #{:blocked} (set (map :status (:backlog (lead/project @(:state rt)))))))))

(deftest empty-backlog-schedule-does-not-consume-models
  (let [{:keys [rt calls clock]} (fixture)]
    (lead/put! rt lead/change assoc :backlog [])
    (lead/configure! rt {:enabled? true :mode :active :interval-minutes 15 :maintenance-minutes 240})
    (is (= 901000 (:next-wake-at (lead/lead rt))))
    (reset! clock 901000)
    (lead/tick! rt)
    (is (empty? @calls))
    (is (= 1801000 (:next-wake-at (lead/lead rt))))
    (is (= 0 (:cycles-completed (lead/lead rt))))
    (lead/configure! rt {:enabled? true :mode :maintenance :interval-minutes 15 :maintenance-minutes 240})
    (is (= (+ @clock (* 240 60000)) (:next-wake-at (lead/lead rt))))))

(deftest failed-admission-never-starts-and-clears-active
  (let [{:keys [rt calls]} (fixture)]
    (with-redefs [live/save! (fn [& _] (throw (ex-info "Synthetic disk full" {})))]
      (is (false? (:ok (lead/command! rt {:action :wake-lead}))))
      (is (empty? @calls))
      (is (false? (:active? (lead/lead rt))))
      (is (:storage-error @(:state rt)))
      (is (= :attention (:phase (lead/lead rt)))))))

(deftest failed-launch-records-terminal-turn-and-pauses
  (let [{:keys [rt]} (fixture) rt (assoc rt :start (fn [& _] (throw (ex-info "Synthetic launch failure" {}))))]
    (lead/wake! rt)
    (is (until #(not (:active? (lead/lead rt)))))
    (is (= :failed (:status (first (:turns (lead/project @(:state rt)))))))
    (is (= :attention (:phase (lead/lead rt))))))

(deftest restart-retains-evidence-without-replay
  (let [{:keys [rt calls]} (fixture)]
    (launch-workers! rt calls)
    (let [restarted (lead/runtime {:state-file (:state-file rt) :start (fn [& _] (throw (ex-info "Must not launch" {})))})
          p (lead/project @(:state restarted))]
      (is (= :attention (get-in p [:lead :phase])))
      (is (= session (get-in p [:lead :session])))
      (is (false? (get-in p [:lead :schedule-enabled?])))
      (is (not-any? #(= :running (:status %)) (:turns p)))
      (is (= #{:blocked} (set (map :status (:backlog p))))))
    (lead/pause! rt) (resolve-workers! calls)
    (is (until #(not (:active? (lead/lead rt)))))))

(deftest invalid-contracts-cannot-invent-work-or-accept-failure
  (let [p (lead/new-project) results {"operator-guide" {:valid? false}}]
    (is (lead/valid-plan? p plan))
    (is (not (lead/valid-plan? p (assoc-in plan ["assignments" 0 "task_id"] "outside"))))
    (is (not (lead/valid-plan? p (assoc plan "assignments" [(first (get plan "assignments")) (first (get plan "assignments"))]))))
    (is (not (lead/valid-worker? "operator-guide" (artifact "outside"))))
    (is (not (lead/valid-review? results {"summary" "Accept" "decisions" [{"task_id" "operator-guide" "accept" true "reason" "No"}]})))
    (is (lead/valid-review? results {"summary" "Reject" "decisions" [{"task_id" "operator-guide" "accept" false "reason" "Invalid result"}]}))))

(deftest project-note-is-next-wake-context-and-does-not-call-a-model
  (let [{:keys [rt calls]} (fixture)]
    (is (:ok (lead/command! rt {:action :message :scope lead/id :text "Keep Electric."})))
    (is (= ["Keep Electric."] (:project-notes (lead/context @(:state rt)))))
    (is (empty? @calls))
    (is (:ok (lead/command! rt {:action :add-lead-task :title "Explain one outcome" :acceptance "A short written brief."})))
    (is (= 3 (count (lead/ready (lead/project @(:state rt))))))
    (lead/put! rt lead/change assoc-in [:lead :cycles-completed] 3)
    (is (false? (:ok (lead/command! rt {:action :wake-lead}))))
    (is (false? (:ok (lead/command! rt {:action :configure-lead :enabled? true :mode :active :interval-minutes 15 :maintenance-minutes 240}))))))

(deftest oversized-mandatory-context-fails-before-any-model-call
  (let [{:keys [rt calls]} (fixture)]
    (lead/put! rt lead/change update-in [:brief :decisions] conj (apply str (repeat 2000 "Settled. ")))
    (lead/wake! rt)
    (is (until #(not (:active? (lead/lead rt)))))
    (is (empty? @calls))
    (is (= :attention (:phase (lead/lead rt))))
    (is (= :cycle-failed (:stop-reason (lead/lead rt))))
    (is (.contains (:last-error (lead/lead rt)) "PROJECT CONTEXT budget"))
    (is (= #{:ready} (set (map :status (:backlog (lead/project @(:state rt)))))))))

(deftest assignment-to-task-omitted-from-context-is-refused-before-workers
  (let [{:keys [rt calls]} (fixture)
        extra (vec (for [i (range 2000)] {:id (str "extra-" i) :title (str "Extra " i) :status :ready
                                          :acceptance (apply str (repeat 10 "Complete criterion. "))}))
        omitted "extra-1999"]
    (lead/put! rt lead/change update :backlog into extra)
    (let [ctx (lead/context @(:state rt))]
      (is (not (contains? (set (map :id (:backlog ctx))) omitted)))
      (is (contains? (set (map :id (lead/ready (lead/project @(:state rt))))) omitted))
      (is (lead/valid-plan? (lead/project @(:state rt)) {"summary" "s" "assignments" [{"task_id" omitted "provider" "claude" "instructions" "x"}]})))
    (lead/wake! rt)
    (wait-calls calls 1)
    (is (.contains (get-in @calls [0 :request :prompt]) "bounded, partial view"))
    (deliver (:handle (first @calls))
             (complete {"summary" "Pick an omitted task." "assignments" [{"task_id" omitted "provider" "claude" "instructions" "Write it."}]}))
    (is (until #(not (:active? (lead/lead rt)))))
    (is (= 1 (count @calls)))
    (is (not-any? #(= :worker (:kind %)) (:turns (lead/project @(:state rt)))))
    (is (not-any? #(= :working (:status %)) (:backlog (lead/project @(:state rt)))))
    (is (= :ready (:status (some #(when (= omitted (:id %)) %) (:backlog (lead/project @(:state rt)))))))
    (is (.contains (:last-error (lead/lead rt)) "not ready in the supplied project context"))
    (is (= :cycle-failed (:stop-reason (lead/lead rt))))
    (is (= session (:session (lead/lead rt))))))

(deftest context-projection-leaves-persisted-state-unchanged
  (let [{:keys [rt]} (fixture)]
    (lead/command! rt {:action :message :scope lead/id :text "Keep Electric."})
    (let [state @(:state rt) saved (slurp (:state-file rt))]
      (lead/context state)
      (lead/context state {:max-bytes 9000})
      (is (= state @(:state rt)))
      (is (= saved (slurp (:state-file rt))))
      (is (= #{:brief :implementation :backlog :artifacts :prior-summary :project-notes :context-budget}
             (set (keys (lead/context state))))))))

(deftest completed-response-survives-artifact-write-failure
  (let [{:keys [rt calls]} (fixture)]
    (launch-workers! rt calls)
    (with-redefs [lead/artifact! (fn [& _] (throw (ex-info "Synthetic artifact disk failure" {})))]
      (resolve-workers! calls)
      (is (until #(not (:active? (lead/lead rt)))))
      (let [turns (filter #(= :worker (:kind %)) (:turns (lead/project @(:state rt))))]
        (is (= 2 (count turns)))
        (is (every? #(= :completed (:status %)) turns))
        (is (every? #(>= (count (get-in % [:response-data "artifact"])) 200) turns)))
      (is (= :attention (:phase (lead/lead rt))))
      (is (= 3 (count @calls))))))

(deftest completed-response-survives-state-save-failure
  (let [{:keys [rt calls]} (fixture)]
    (lead/wake! rt) (wait-calls calls 1)
    (with-redefs [live/save! (fn [& _] (throw (ex-info "Synthetic state disk failure" {})))]
      (deliver (:handle (first @calls)) (complete plan))
      (is (until #(not (:active? (lead/lead rt)))))
      (is (= plan (:response-data (first (:turns (lead/project @(:state rt)))))))
      (is (:storage-error @(:state rt)))
      (is (= 1 (count @calls))))))

(deftest shutdown-closes-admission-before-handles-finish
  (let [{:keys [rt calls]} (fixture)
        rt (assoc rt :cancel (fn [h] (deliver h (complete plan)) true))]
    (lead/wake! rt) (wait-calls calls 1)
    (lead/shutdown! rt)
    (is (until #(not (:active? (lead/lead rt)))))
    (is (= 1 (count @calls)))
    (is @(:closing? rt))
    (is (false? (:ok (lead/command! rt {:action :wake-lead}))))
    (is (= plan (:response-data (first (:turns (lead/project @(:state rt)))))))))

(deftest explicit-revision-preserves-artifact-and-never-starts-or-resets-unknown
  (let [{:keys [rt calls]} (fixture)]
    (lead/put! rt (fn [s] (-> s
                             (lead/item-change "operator-guide" #(assoc % :status :blocked :review-status :rejected
                                                                          :artifact-text "Saved candidate" :artifact-path "previous.md"))
                             (lead/task-change "operator-guide" #(assoc % :status :blocked))
                             (lead/change assoc :turns [{:status :completed}])
                             (lead/change update :lead assoc :phase :attention :stop-reason :review-rejected))))
    (is (:ok (lead/command! rt {:action :revise-lead-task :item-id "operator-guide"})))
    (is (= :idle (:phase (lead/lead rt))))
    (is (empty? @calls))
    (let [i (first (:items (lead/project @(:state rt))))]
      (is (= :next (:status i)))
      (is (= "Saved candidate" (:artifact-text i)))
      (is (:revision-requested? i)))
    (is (false? (:ok (lead/command! rt {:action :revise-lead-task :item-id "operator-guide"}))))
    (lead/put! rt (fn [s] (-> s
                             (lead/item-change "operator-guide" #(assoc % :revision-requested? false))
                             (lead/change assoc :turns [{:status :interrupted}]))))
    (is (false? (:ok (lead/command! rt {:action :revise-lead-task :item-id "operator-guide"}))))))

(deftest revision-cannot-clear-unrelated-attention
  (let [{:keys [rt calls]} (fixture)]
    (lead/put! rt (fn [s] (-> s
                             (lead/item-change "operator-guide" #(assoc % :status :done :review-status :accepted))
                             (lead/change assoc :turns [{:status :completed}])
                             (lead/change update :lead assoc :phase :attention :stop-reason :cycle-failed :last-error "Bad plan"))))
    (is (false? (:ok (lead/command! rt {:action :revise-lead-task :item-id "operator-guide"}))))
    (is (= :attention (:phase (lead/lead rt))))
    (is (= "Bad plan" (:last-error (lead/lead rt))))
    (is (empty? @calls))))

(deftest assignment-does-not-inherit-a-prior-review-decision
  (let [{:keys [rt calls]} (fixture)]
    (lead/put! rt lead/item-change "operator-guide" #(assoc % :review-status :accepted :revision-requested? true :artifact-text "Previous artifact"))
    (launch-workers! rt calls)
    (let [i (first (:items (lead/project @(:state rt))))]
      (is (= :pending (:review-status i)))
      (is (false? (:revision-requested? i)))
      (is (:previous-artifact? i)))
    (lead/pause! rt) (resolve-workers! calls)
    (is (until #(not (:active? (lead/lead rt)))))
    (is (= :cycle-failed (:stop-reason (lead/lead rt))))
    (is (false? (:ok (lead/command! rt {:action :revise-lead-task :item-id "operator-guide"}))))))
