(ns dogfood.registration-review-evidence
  (:require [clajent.git :as git] [clojure.java.io :as io] [clojure.string :as str]))
(load-file "dogfood/workflows/agent_attempt.clj")
(defn -main [output]
  (when-not *assert* (throw (ex-info "Evidence checks require assertions" {})))
  (let [target (.getCanonicalPath (io/file ".")) path "test/clajent/skills_test.clj"
        read! dogfood.agent-attempt/read! sha dogfood.agent-attempt/sha
        d "dogfood/attempts/executable-work/003/"
        tested (get-in (read! (str d "005-verification/attempt.edn")) [:target :revision])
        reviewed (get-in (read! (str d "006-review/attempt.edn")) [:review-binding :reviewed-head])
        head (git/resolve-commit target "HEAD")
        tested-text (git/git target "show" (str tested ":" path))
        reviewed-text (git/git target "show" (str reviewed ":" path)) working (slurp path)
        changed (str/split-lines (str/trim (git/git target "diff" "--name-only" tested reviewed)))
        tree #(git/git target "ls-tree" "-r" % "--" "src" "test" "examples" "deps.edn" "bb.edn")
        base "5219264388024003190ae028aa1d571fe6d240e9" prior "117b9d442351da48cd7f3ff64b06f50b2599f50c"
        registration (mapv (fn [rt]
                             (let [p (str d "004-focused/raw/" rt "-facts.edn") r (read! p)
                                   sel-path (str d "004-focused/raw/" rt "-selection-facts.edn") sel (read! sel-path)]
                               (assert (true? (:passed? r))) (assert (true? (:passed? sel)))
                               (assert (= 18 (count (:declared r))))
                               (assert (= (:declared r) (:top-level r) (:registered-before r)
                                          (get-in r [:first-pass :visited]) (get-in r [:second-pass :visited])))
                               {:runtime rt :facts-sha256 (sha (slurp p)) :selection-facts-sha256 (sha (slurp sel-path))
                                :declared (:declared r) :registered-before (:registered-before r)
                                :first-visited (get-in r [:first-pass :visited]) :second-visited (get-in r [:second-pass :visited])
                                :targeted (select-keys (:targeted sel) [:selected :visited :counts]) :passed? true})) ["bb" "jvm"])]
    (assert (= tested-text reviewed-text working))
    (assert (every? #(str/starts-with? % "dogfood/") changed))
    (assert (= (tree tested) (tree reviewed) (tree head)))
    (assert (= (tree base) (tree prior)))
    (dogfood.agent-attempt/save! output
      {:runtime (if (System/getProperty "babashka.version") :bb :jvm) :cwd target :assertions-enabled? *assert*
       :tested tested :reviewed reviewed :head head :path path :sha256 (sha working)
       :tested-sha256 (sha tested-text) :reviewed-sha256 (sha reviewed-text)
       :tested-blob (str/trim (git/git target "rev-parse" (str tested ":" path)))
       :reviewed-blob (str/trim (git/git target "rev-parse" (str reviewed ":" path)))
       :tested-to-reviewed-paths changed :registration registration
       :base-protected-tree-sha256 (sha (tree base)) :prior-tested-protected-tree-sha256 (sha (tree prior))
       :guard-witness {:helper "dogfood/workflows/registration_guard_probe.clj" :helper-sha256 (sha (slurp "dogfood/workflows/registration_guard_probe.clj"))
                       :nested "Append (do (deftest invented...)); fails equality of all-depth/top-level declarations."
                       :duplicate "Append duplicate top-level strict-validation name; fails uniqueness."
                       :missing "Return nil for namespace io/resource; fails resource presence."
                       :expected-counts-each {:test 1 :pass 2 :fail 1 :error 0}}
       :prior-observation-limits "Original native commands used absolute cwd in public process options, but did not print dynamic assertion status; this fresh witness observes it and independently validates captured facts. Seed/example identity is argv plus successful exit, not suite runtime marker."
       :scope-duplication "Two identical scope maps came from distinct BB/JVM invocations, whose markers/receipts are retained; Git byte facts are runtime-neutral."
       :passed? true})
    (prn {:actual-cwd target :assertions-enabled? *assert* :tested-reviewed-working-identical true :registered-name-sets-equal true})))
