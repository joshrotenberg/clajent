(ns clajent.workflow
  "Runnable synthetic three-issue workflow. Requires no provider or network."
  (:require [clajent.run :as run]
            [clajent.task :as task]
            [clojure.pprint :as pprint]))

(def issues [{:number 101 :title "Fixture one"}
             {:number 102 :title "Fixture two"}
             {:number 103 :title "Fixture three"}])

(defn work-issue [ctx issue]
  (task/run! ctx {:key [:issue (:number issue)] :input issue}
             (fn [ctx]
               (let [plan (task/run! ctx {:key :plan}
                                     (fn [_] {:issue (:number issue) :steps ["implement" "check"]}))
                     change (task/run! ctx {:key :implement :input plan}
                                       (fn [_] {:issue (:number issue) :synthetic-change true}))
                     review (task/run! ctx {:key :review :input change}
                                       (fn [_] {:accepted? true :synthetic? true}))]
                 (run/emit! ctx :issue/reviewed review)
                 (run/artifact! ctx (str "issue-" (:number issue) "-review") review)
                 {:issue (:number issue) :review review}))))

(defn batch [ctx issues]
  (task/map! ctx {:concurrency 3} work-issue issues))

(defn -main
  "Run the invented workflow, optionally saving a journal to an absolute directory."
  [& [journal-dir]]
  (let [result (run/run! (cond-> {:name "three-issue-fixture" :input issues}
                          journal-dir (assoc :journal-dir journal-dir))
                         #(batch % issues))]
    (pprint/pprint (assoc (select-keys result [:id :status :value :journal :error])
                        :task-count (count (:tasks result))))))
