(ns dogfood.registration-guard-probe
  (:require [clojure.test :as test] [clojure.java.io :as io]
            [clajent.skills-test] [clajent.tools-test-support :refer [with-directory write!]]))
(defn -main [output]
  (let [guard (ns-resolve 'clajent.skills-test 'deftests-are-top-level-so-they-register-at-load)
        resource io/resource source (slurp (resource "clajent/skills_test.clj")) rows (atom [])]
    (assert (:test (meta guard)))
    (with-directory
      (fn [root]
        (doseq [[label suffix] [[:nested "\n(do (deftest invented-nested-registration (is true)))\n"]
                                [:duplicate "\n(deftest strict-validation-normalizes-only-explicit-legacy-operations (is true))\n"]
                                [:missing nil]]]
          (let [file (when suffix (write! root (str (name label) ".clj") (str source suffix)))
                counts (binding [test/*report-counters* (ref test/*initial-report-counters*)]
                         (with-redefs [io/resource (fn [path] (if (= path "clajent/skills_test.clj")
                                                               (when file (.toURL (.toURI (io/file file)))) (resource path)))]
                           (test/test-vars [guard]))
                         @test/*report-counters*)]
            (assert (= {:test 1 :pass 2 :fail 1 :error 0} counts))
            (swap! rows conj {:case label :expected-rejection? true :counts counts})))))
    (spit output (str (pr-str {:runtime (if (System/getProperty "babashka.version") :bb :jvm) :rows @rows :passed? true}) "\n"))
    (prn {:expected-guard-rejections (count @rows) :passed? true})))
