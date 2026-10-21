(ns clajent.skills-example
  "Explicit skill selection in an ordinary work program. Passive on require."
  (:require [clajent.skills :as skills] [clajent.run :as run] [clajent.task :as task]
            [clojure.java.io :as io]))
(def api-index
  '#{clajent.run/run! clajent.run/start! clajent.run/cancel! clajent.run/snapshot
     clajent.task/run! clajent.task/map! clajent.task/agent! clajent.task/process!
     clajent.workflow/work-issue clajent.workflow/batch clajent.skills-example/demo})
(defn demo [catalog-root]
  (run/run! {:name "explicit-skill-context"}
    (fn [ctx]
      (let [loaded (task/run! ctx {:key :read-guidance}
                     (fn [_] (mapv #(skills/read-catalog catalog-root % {:api-index api-index})
                                    '[clajent.run clajent.task])))
            selected (skills/select (mapv :definition loaded)
                       {:namespaces '[clajent.run clajent.task]
                        :operations '[clajent.run/run! clajent.task/run! clajent.task/map!]})
            rendered (task/run! ctx {:key :render-guidance}
                       (fn [_] (skills/render selected {:max-chars 12000})))]
        {:loaded (mapv #(dissoc % :definition) loaded) :selected (:pins selected)
         :context rendered :provider-started? false}))))
(defn -main [checkout]
  (let [result (demo (.getCanonicalPath (io/file checkout "dogfood/skills")))
        receipt (get-in result [:value :context])]
    (assert (= :completed (:status result)))
    (assert (:complete? receipt))
    (prn {:status (:status result) :selected (get-in result [:value :selected])
          :context (dissoc receipt :text) :provider-started? false})))
