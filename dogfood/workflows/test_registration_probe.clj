(ns dogfood.test-registration-probe
  "Passive, concrete round-three test inventory/registration witness."
  (:require [clojure.test :as test] [clojure.java.io :as io]
            [clojure.walk :as walk] [clajent.skills-test]))
(def target-ns 'clajent.skills-test)
(defn declarations []
  (with-open [r (java.io.PushbackReader. (io/reader "test/clajent/skills_test.clj"))]
    (binding [*read-eval* false]
      (let [forms (loop [xs []] (let [x (read {:eof ::eof} r)] (if (= ::eof x) xs (recur (conj xs x)))))
            tests (atom [])]
        (walk/postwalk (fn [x] (when (and (seq? x) (= 'deftest (first x))) (swap! tests conj (second x))) x) forms)
        {:declared (vec (sort @tests))
         :top-level (vec (sort (map second (filter #(and (seq? %) (= 'deftest (first %))) forms))))}))))
(defn registered []
  (vec (sort (for [[n v] (ns-interns target-ns) :when (:test (meta v))] n))))
(defn pass! []
  (let [visited (atom []) reporter test/report
        result (with-redefs [test/report (fn [m]
                                          (when (= :begin-test-var (:type m)) (swap! visited conj (:name (meta (:var m)))))
                                          (reporter m))]
                 (test/run-tests target-ns))]
    {:counts result :visited (vec (sort @visited)) :registered-after (registered)}))
(defn -main [output]
  (let [{:keys [declared top-level] :as inventory} (declarations)
        before (registered) first-pass (pass!) second-pass (pass!)
        passed? (and (= (count declared) (count (set declared)))
                     (= declared top-level before (:visited first-pass) (:visited second-pass))
                     (every? #(zero? (+ (get-in % [:counts :fail]) (get-in % [:counts :error]))) [first-pass second-pass]))
        facts (merge inventory {:runtime (if (System/getProperty "babashka.version") :bb :jvm)
                                :registered-before before :first-pass first-pass :second-pass second-pass :passed? passed?})]
    (io/make-parents output) (spit output (str (pr-str facts) "\n"))
    (prn (dissoc facts :first-pass :second-pass))
    (assert passed? "Registration/coverage gate failed; facts retained before rejection")))
