(ns dogfood.reader-review-evidence
  "Supplemental round-two review witnesses, with no product mutation."
  (:require [clajent.git :as git] [clojure.test :as test] [clojure.edn :as edn]
            [clojure.java.io :as io] [clojure.string :as str]))
(load-file "dogfood/workflows/reader_boundary_probe.clj")
(load-file "dogfood/workflows/agent_attempt.clj")
(defn -main [output]
  (let [target (.getCanonicalPath (io/file "."))
        tested "117b9d442351da48cd7f3ff64b06f50b2599f50c" head (git/resolve-commit target "HEAD")
        paths ["src/clajent/skills.clj" "test/clajent/skills_test.clj" "docs/SKILLS.md"]
        blobs (mapv (fn [p]
                      (let [before (git/git target "show" (str tested ":" p))
                            now (slurp p) committed (git/git target "show" (str head ":" p))]
                        (assert (= before now committed))
                        {:path p :tested-blob (str/trim (git/git target "rev-parse" (str tested ":" p)))
                         :head-blob (str/trim (git/git target "rev-parse" (str head ":" p)))
                         :sha256 (dogfood.agent-attempt/sha now)})) paths)
        changed (str/split-lines (str/trim (git/git target "diff" "--name-only" tested head)))
        cases (concat [["prefix-metadata" "#: ; c\r^:x a{}" :unsupported-skill-edn]
                       ["prefix-character" "#: ; c\r\\a{}" :unsupported-skill-edn]
                       ["prefix-depth" (str "#: ; c\r" (apply str (repeat 33 "[")) "0" (apply str (repeat 33 "]"))) :unsupported-skill-edn]
                       ["mid-token-rejection" "a#b" :unsupported-skill-edn]]
                      (map #(vector (str "quoted-comment-" (pr-str %)) (str "; \" [[" % "^:x {}") :unsupported-skill-edn) ["\n" "\r" "\r\n"]))
        rows (mapv (fn [[label text expected]]
                     (let [r (dogfood.reader-boundary-probe/admission text)]
                       (assert (= {:reader-admissions 0 :kind expected} r))
                       (assoc r :case label))) cases)
        mid-token (dogfood.reader-boundary-probe/admission "x#:a{}")
        _ (assert (= {:reader-admissions 1 :kind :reader-admitted} mid-token))
        vars (mapv resolve '[clajent.skills-test/reader-preflight-ends-comments-at-lf-or-cr
                             clajent.skills-test/reader-preflight-admits-only-direct-bounded-namespace-map-headers
                             clajent.skills-test/valid-definitions-survive-comment-terminators-and-namespaced-maps])
        counts (binding [test/*report-counters* (ref test/*initial-report-counters*)]
                 (assert (every? (comp :test meta) vars))
                 (test/test-vars vars) @test/*report-counters*)
        result {:runtime (if (System/getProperty "babashka.version") :bb :jvm)
                :tested-commit tested :reviewed-head head :product-blobs blobs :changed-paths-since-tested changed
                :source-scope-diff-stat (git/git target "diff" "--stat" "019de8d75f339a75b4708cfe600b0a2635709563" tested "--" "src/clajent/skills.clj")
                :source-scope-diff-sha256 (dogfood.agent-attempt/sha (git/git target "diff" "019de8d75f339a75b4708cfe600b0a2635709563" tested "--" "src/clajent/skills.clj"))
                :new-test-counts counts :base-totals {:bb [838 14368] :jvm [838 14370] :evidence "009/045-verification"}
                :candidate-totals {:bb [841 14555] :jvm [841 14557] :evidence "executable-work/002/008-verification"}
                :runtime-difference "Inherited two JVM-only synthetic StackOverflowError assertions in schedule_recovery_test.clj."
                :negative-rows rows :mid-token-characterization mid-token}]
    (assert (every? #(str/starts-with? % "dogfood/") changed))
    (assert (= {:test 3 :pass 187 :fail 0 :error 0} counts))
    (spit output (str (pr-str result) "\n"))
    (prn {:new-test-counts counts :negative-witnesses (count rows) :exact-product-blobs true})))
