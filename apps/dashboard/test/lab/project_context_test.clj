(ns lab.project-context-test
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [lab.project-context :as pc]
            [lab.project-lead :as lead]))

(defn utf8-bytes [s] (count (.getBytes ^String s "UTF-8")))
(defn exact-size? [v]
  (= (get-in v [:context-budget :bytes]) (utf8-bytes (pc/serialize v))))
(defn task [i status]
  {:id (str "task-" i) :title (str "Task " i) :status status
   :acceptance (str "Acceptance for task " i ". " (apply str (repeat 8 "Write the complete section. ")))})
(defn big-project [statuses]
  (let [backlog (vec (map-indexed (fn [i s] (task i s)) statuses))]
    (assoc (lead/new-project) :backlog backlog
           :items (mapv (fn [t] {:id (:id t) :updated-order (when (= :done (:status t)) (parse-long (subs (:id t) 5)))})
                        backlog))))
(defn view [p & [opts]] (pc/view p [] lead/implementation (or opts {})))
(defn included [v] (set (map :id (:backlog v))))

(deftest normal-project-keeps-key-fields-and-is-complete
  (let [p (lead/new-project) notes ["Keep Electric." "Short note."]
        v (pc/view p notes lead/implementation)]
    (is (= (:brief p) (:brief v)))
    (is (= (:backlog p) (:backlog v)))
    (is (= (get-in p [:lead :last-summary]) (:prior-summary v)))
    (is (= notes (:project-notes v)))
    (is (= lead/implementation (:implementation v)))
    (is (true? (get-in v [:context-budget :complete?])))
    (is (= {:tasks {} :artifact-refs 0 :notes 0 :prior-summary 0} (get-in v [:context-budget :omitted])))
    (is (= pc/default-max-bytes (get-in v [:context-budget :max-bytes])))
    (is (exact-size? v))
    (is (str/starts-with? (pc/completeness v) "PROJECT below is the complete"))))

(deftest mandatory-material-is-whole-or-refused
  (let [decision (apply str (repeat 3000 "Settled decision text. "))
        p (update-in (lead/new-project) [:brief :decisions] conj decision)]
    (testing "large decisions that fit are kept whole even when optional material is dropped"
      (let [v (view p {:max-bytes 90000})]
        (is (= (:brief p) (:brief v)))
        (is (some #{decision} (get-in v [:brief :decisions])))
        (is (exact-size? v))))
    (testing "mandatory material over budget throws instead of clipping"
      (let [e (try (view p) nil (catch clojure.lang.ExceptionInfo e e))]
        (is (= :mandatory-context-over-budget (:reason (ex-data e))))
        (is (< (:max-bytes (ex-data e)) (:bytes (ex-data e))))
        (is (str/includes? (ex-message e) "No model call started"))))))

(deftest thousands-of-tasks-follow-priority-with-bounded-omissions
  (let [statuses (concat (repeat 1500 :done) (repeat 1500 :ready) [:other-status] (repeat 3 :blocked) (repeat 2 :working))
        p (big-project statuses)
        v (view p)
        ids (included v)
        budget (:context-budget v)
        ready-ids (map :id (filter #(= :ready (:status %)) (:backlog p)))]
    (is (<= (:bytes budget) pc/default-max-bytes))
    (is (exact-size? v))
    (is (false? (:complete? budget)))
    (is (every? ids (map :id (filter #(#{:working :blocked} (:status %)) (:backlog p)))))
    (testing "ready tasks are a backlog-order prefix and done tasks wait for all ready ones"
      (is (seq (filter ids ready-ids)))
      (is (= (filter ids ready-ids) (take (count (filter ids ready-ids)) ready-ids)))
      (is (not-any? #(= :done (:status %)) (:backlog v))))
    (is (= (count (:backlog p)) (+ (count ids) (reduce + (vals (:tasks (:omitted budget)))))))
    (is (= {:done 1500 :other 1} (dissoc (:tasks (:omitted budget)) :ready)))
    (is (< (count (pr-str (:omitted budget))) 200))
    (is (= v (view p)) "selection is deterministic")
    (testing "recent done tasks are preferred once active work is included"
      (let [v (view (big-project (concat (repeat 2000 :done) [:ready])))
            done (keep #(when (= :done (:status %)) (parse-long (subs (:id %) 5))) (:backlog v))]
        (is (contains? (included v) "task-2000"))
        (is (= (range (- 2000 (count done)) 2000) done))))))

(deftest tasks-are-whole-or-omitted
  (let [acceptance (apply str (repeat 100 "Every criterion must remain intact. "))
        p (assoc (lead/new-project) :backlog (vec (for [i (range 40)] (assoc (task i :done) :acceptance acceptance))))
        v (view p {:max-bytes 30000})]
    (is (< 0 (count (:backlog v)) 40))
    (is (every? (set (:backlog p)) (:backlog v)))
    (is (every? #(= acceptance (:acceptance %)) (:backlog v)))))

(deftest escaping-and-multibyte-content-are-measured-exactly
  (let [note (str "Quote \" backslash \\ newline \n tab \t café 日本語 😀 " (apply str (repeat 400 "λ😀")))
        p (assoc-in (lead/new-project) [:backlog 0 :acceptance] (str "Keep \"quoted\" \\path\\ ünïcödé 🚀" (apply str (repeat 300 "界"))))
        v (pc/view p [note note] lead/implementation)
        s (pc/serialize v)]
    (is (exact-size? v))
    (is (< (count s) (utf8-bytes s)))
    (is (= v (edn/read-string s)))
    (is (= [note note] (:project-notes v)))
    (testing "ambient print limits do not change the view or its measured size"
      (is (= v (binding [*print-length* 2 *print-level* 2] (pc/view p [note note] lead/implementation))))
      (is (= s (binding [*print-length* 2 *print-level* 2] (pc/serialize v)))))
    (testing "a budget exactly at the serialized size is honored"
      (let [same-width (pc/view p [note note] lead/implementation {:max-bytes 9999})
            size (get-in same-width [:context-budget :bytes])
            tight (pc/view p [note note] lead/implementation {:max-bytes size})
            under (pc/view p [note note] lead/implementation {:max-bytes (dec size)})]
        (is (true? (get-in tight [:context-budget :complete?])))
        (is (= size (get-in tight [:context-budget :bytes])))
        (is (= 1 (get-in under [:context-budget :omitted :notes])))
        (is (<= (get-in under [:context-budget :bytes]) (dec size)))
        (is (exact-size? under))))))

(deftest notes-keep-newest-and-count-older-omissions
  (let [notes (mapv #(str "note " %) (range 20))
        v (pc/view (lead/new-project) notes lead/implementation)]
    (is (= (subvec notes 8) (:project-notes v)))
    (is (= 8 (get-in v [:context-budget :omitted :notes])))
    (is (false? (get-in v [:context-budget :complete?])))
    (is (str/includes? (pc/completeness v) "partial"))))

(deftest artifacts-are-references-only-and-source-is-unchanged
  (let [p (-> (lead/new-project)
              (assoc-in [:items 0 :artifact-text] "SECRET ARTIFACT BODY")
              (assoc-in [:items 0 :artifact-path] "/tmp/a/operator-guide.md")
              (assoc-in [:items 0 :review-status] :accepted)
              (assoc :worker-results {"operator-guide" {:artifact "SECRET WORKER BODY"}}
                     :turns [{:id "t1" :response-data {"artifact" "RAW TURN RECORD"}}]))
        before p
        v (pc/view p ["n"] lead/implementation)
        s (pc/serialize v)]
    (is (= [{:task-id "operator-guide" :path "/tmp/a/operator-guide.md" :review-status :accepted}] (:artifacts v)))
    (is (not-any? #(str/includes? s %) ["SECRET ARTIFACT BODY" "SECRET WORKER BODY" "RAW TURN RECORD" ":turns" ":response-data"]))
    (is (= before p))))

(deftest oversized-optional-work-does-not-hide-smaller-work-or-notes
  (let [p (assoc (lead/new-project) :backlog
                 [(assoc (task 0 :blocked) :acceptance (apply str (repeat 40000 "x")))
                  (task 1 :ready)])
        v (pc/view p ["A recent correction"] lead/implementation)]
    (is (= #{"task-1"} (included v)))
    (is (= 1 (get-in v [:context-budget :omitted :tasks :blocked])))
    (is (= ["A recent correction"] (:project-notes v)))
    (is (exact-size? v))))
