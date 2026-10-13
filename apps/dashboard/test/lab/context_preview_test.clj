(ns lab.context-preview-test
  (:require [clojure.test :refer [deftest is]]
            [lab.project-context :as pc]
            [lab.project-lead :as lead]))

(defn state [] {:projects [(lead/new-project)] :messages {lead/id []}})

(deftest complete-preview-is-the-exact-current-context
  (let [s (state)
        preview (with-redefs [lead/invoke! (fn [& _] (throw (Exception. "No provider call allowed")))]
                  (lead/context-preview s lead/id))]
    (is (= :available (:status preview)))
    (is (true? (get-in preview [:budget :complete?])))
    (is (= (pc/serialize (lead/context s)) (:text preview)))
    (is (= (count (.getBytes ^String (:text preview) "UTF-8")) (get-in preview [:budget :bytes])))
    (is (= 2 (:ready-tasks preview)))
    (is (= 1 (get-in preview [:included :prior-summary])))))

(deftest partial-preview-keeps-omissions-and-safe-references
  (let [s (-> (state)
              (assoc-in [:messages lead/id] (mapv #(hash-map :role :user :text (str %)) (range 15)))
              (assoc-in [:projects 0 :items 0 :artifact-path] "/tmp/<script>.md")
              (assoc-in [:projects 0 :items 0 :artifact-text] "UNSENT ARTIFACT BODY"))
        preview (lead/context-preview s lead/id)]
    (is (false? (get-in preview [:budget :complete?])))
    (is (= 3 (get-in preview [:budget :omitted :notes])))
    (is (= 1 (get-in preview [:included :artifacts])))
    (is (not (.contains ^String (:text preview) "UNSENT ARTIFACT BODY")))))

(deftest over-budget-and-other-projects-are-explicit
  (let [s (update-in (state) [:projects 0 :brief :decisions] conj (apply str (repeat 30000 "x")))
        result (lead/context-preview s lead/id)]
    (is (= :over-budget (:status result)))
    (is (> (:bytes result) (:max-bytes result)))
    (is (not (contains? result :text)))
    (is (= :unavailable (:status (lead/context-preview s "another-project"))))
    (is (= :unavailable (:status (lead/context-preview {:projects []} lead/id))))))

(deftest malformed-state-is-unavailable-without-leaking-errors
  (let [s (assoc-in (state) [:projects 0 :backlog] 42)
        preview (lead/context-preview s lead/id)]
    (is (= :unavailable (:status preview)))
    (is (not (contains? preview :text))))
  (let [s (update (state) :projects conj (assoc (lead/new-project) :id "other"))]
    (is (= :unavailable (:status (lead/context-preview s "other"))))))

(deftest omitted-ready-tasks-and-artifacts-remain-explicit
  (let [s (-> (state)
              (update-in [:projects 0 :backlog] #(mapv (fn [task] (assoc task :acceptance (apply str (repeat 30000 "x")))) %))
              (assoc-in [:projects 0 :items 0 :artifact-path] "/tmp/reference.md"))
        preview (lead/context-preview s lead/id)]
    (is (= :available (:status preview)))
    (is (zero? (:ready-tasks preview)))
    (is (= 2 (get-in preview [:budget :omitted :tasks :ready])))
    (is (= 1 (get-in preview [:budget :omitted :artifact-refs])))
    (is (= 0 (get-in preview [:included :tasks])))))
