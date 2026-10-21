(ns dogfood.probe-skills-bounds
  "Focused caller checks of remaining bounds and actual review pin evidence. Passive load."
  (:require [clajent.skills :as skills] [clojure.edn :as edn]
            [clojure.java.io :as io] [clojure.string :as str]))
(load-file "dogfood/workflows/agent_attempt.clj")
(defn sample []
  {:format :clajent.skill/v1 :id :invented.work/overview :version 1 :namespace 'invented.work
   :summary "s" :operations {'invented.work/a {:purpose "p" :arguments [] :returns "r" :invariants []}}
   :provenance {:status :proposed :library-revision nil :sources []}})
(defn reason [report] (get-in report [:diagnostics 0 :reason]))
(defn nodes [x] (count (tree-seq coll? #(if (map? %) (mapcat identity %) %) x)))
(defn characters [x]
  (reduce + 0 (map #(if (or (string? %) (symbol? %) (keyword? %)) (count (str %)) 0)
                   (tree-seq coll? #(if (map? %) (mapcat identity %) %) x))))
(defn -main []
  ;; Character budget: all strings stay <=8192; control only total payload length.
  (let [d (assoc (sample) :pitfalls (vec (repeat 33 "x")))
        remaining (- 262144 (characters d)) q (quot remaining 33) r (rem remaining 33)
        exact (assoc d :pitfalls (mapv #(apply str (repeat (+ 1 q (if (< % r) 1 0)) "x")) (range 33)))
        over (update-in exact [:pitfalls 0] str "x")]
    (assert (= 262144 (characters exact)))
    (assert (:valid? (skills/validate exact)))
    (assert (= :character-limit (reason (skills/validate over)))))
  ;; Node count: complete operation records plus short argument strings add one
  ;; data node each; no field/collection/character bound is exceeded first.
  (let [facts {:purpose "p" :returns "r" :arguments [] :invariants []}
        base (assoc (sample) :operations (into {} (map #(vector (symbol "invented.work" (str "op" %)) facts) (range 128))))
        remaining (- 10000 (nodes base)) q (quot remaining 128) r (rem remaining 128)
        exact (update base :operations
                #(into {} (map-indexed (fn [i [op facts]] [op (assoc facts :arguments (vec (repeat (+ q (if (< i r) 1 0)) "x")))])
                                      (sort-by (comp str key) %))))
        op (first (sort-by str (keys (:operations exact)))) over (update-in exact [:operations op :arguments] conj "x")]
    (assert (= 10000 (nodes exact)))
    (assert (:valid? (skills/validate exact)))
    (assert (= :node-limit (reason (skills/validate over)))))
  (let [d (assoc (sample) :pitfalls (vec (repeat 128 "x")))
        facts (get-in d [:operations 'invented.work/a])
        ops (assoc d :operations (into {} (map #(vector (symbol "invented.work" (str "op" %)) facts) (range 128))))]
    (assert (:valid? (skills/validate d)))
    (assert (= :collection-limit (reason (skills/validate (update d :pitfalls conj "x")))))
    (assert (:valid? (skills/validate ops)))
    (assert (= :collection-limit (reason (skills/validate (assoc-in ops [:operations 'invented.work/extra] facts))))))
  (let [index (conj (set (map #(symbol "invented.work" (str "ref" %)) (range 4095))) 'invented.work/a)]
    (assert (= 4096 (count index)))
    (assert (:valid? (skills/validate (sample) {:api-index index})))
    (try (skills/validate (sample) {:api-index (conj index 'invented.work/one-more)})
         (assert false "Oversized index accepted")
         (catch clojure.lang.ExceptionInfo e (assert (= :invalid-input (:kind (ex-data e)))))))
  (doseq [name ["name#" "name^" "name\\"]]
    (let [d (assoc-in (sample) [:operations (symbol "invented.work" name)]
                     {:purpose "p" :arguments [] :returns "r" :invariants []})]
      (assert (false? (:valid? (skills/validate d))))))
  (let [root "dogfood/attempts/011/012-review/raw/"
        g (edn/read-string (slurp (str root "runtime-guidance.edn")))
        text (slurp (str root "skill.edn") :encoding "UTF-8")
        skill (edn/read-string text) context (slurp (str root "skill-context.txt") :encoding "UTF-8")
        pin (dogfood.agent-attempt/guidance-pin skill text context g)]
    (assert (= (:definition-sha256 pin) (get-in g [:selection :pins 0 :sha256])))
    (assert (= (:operations pin) (get-in g [:selection :pins 0 :operations])))
    (assert (= (:rendered-sha256 pin) (get-in g [:rendered :sha256])))
    (assert (= (:sha256 pin) (dogfood.agent-attempt/sha text))))
  (prn {:runtime (if (System/getProperty "babashka.version") :bb :jvm)
        :exact-node-character-collection-index-bounds :passed
        :conservative-tokens :passed :actual-review-pin :passed}))
