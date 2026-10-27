(ns dogfood.registration-selection-probe
  (:require [clojure.test :as test] [clojure.java.io :as io]))
(load-file "dogfood/workflows/test_registration_probe.clj")
(def legacy-names '[explicit-catalog-does-not-discover-or-follow-symlinks
                    file-reader-is-exact-bounded-strict-utf8-and-tag-free
                    reader-preflight-bounds-depth-even-for-forms-the-schema-would-reject
                    schema-errors-are-visible-without-loading-or-invoking-apis
                    selection-is-explicit-deterministic-and-rejects-ambiguity])
(defn selected-pass! [names]
  (let [seen (atom []) reporter test/report
        counters (binding [test/*report-counters* (ref test/*initial-report-counters*)]
                   (with-redefs [test/report (fn [m]
                                              (when (= :begin-test-var (:type m)) (swap! seen conj (:name (meta (:var m)))))
                                              (reporter m))]
                     (test/test-vars (mapv #(ns-resolve 'clajent.skills-test %) names)))
                   @test/*report-counters*)]
    {:selected (vec names) :visited (vec (sort @seen)) :counts counters}))
(defn -main [output]
  (let [{:keys [declared]} (dogfood.test-registration-probe/declarations)
        before (dogfood.test-registration-probe/registered)
        missing (vec (remove (set before) declared))
        targeted (selected-pass! legacy-names)
        snapshot (selected-pass! before)
        passed? (and (= declared before (:visited snapshot))
                     (= legacy-names (:visited targeted))
                     (= {:test 5 :pass 50 :fail 0 :error 0} (:counts targeted))
                     (every? #(zero? (+ (get-in % [:counts :fail]) (get-in % [:counts :error]))) [targeted snapshot]))
        result {:runtime (if (System/getProperty "babashka.version") :bb :jvm)
                :declared declared :registered-before before :missing-before missing
                :targeted targeted :snapshot snapshot :passed? passed?}]
    (io/make-parents output) (spit output (str (pr-str result) "\n"))
    (prn {:declared (count declared) :registered (count before) :targeted (:counts targeted) :snapshot (:counts snapshot)})
    (assert passed? "Targeted/load-time selection gate failed; facts retained")))
