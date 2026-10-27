(ns dogfood.registration-scope-probe
  (:require [clajent.git :as git] [clojure.java.io :as io] [clojure.string :as str]))
(load-file "dogfood/workflows/agent_attempt.clj")
(defn -main [output]
  (let [target (.getCanonicalPath (io/file ".")) base "5219264388024003190ae028aa1d571fe6d240e9"
        earlier-tested "117b9d442351da48cd7f3ff64b06f50b2599f50c"
        tree #(git/git target "ls-tree" "-r" % "--" "src" "test" "examples" "deps.edn" "bb.edn")
        immutable (git/git target "diff" base "--" "src" "examples" "deps.edn" "bb.edn" "dogfood/skills")
        product-diff (str/trim (git/git target "diff" "--name-only" base "--" "src" "test" "examples" "deps.edn" "bb.edn"))]
    (assert (= (tree base) (tree earlier-tested)))
    (assert (empty? immutable))
    (assert (= "test/clajent/skills_test.clj" product-diff))
    (spit output (str (pr-str {:base base :head (git/resolve-commit target "HEAD")
                              :earlier-base-comparison-tested earlier-tested
                              :base-protected-tree-sha256 (dogfood.agent-attempt/sha (tree base))
                              :base-full-counts {:bb [841 14555] :jvm [841 14557]}
                              :base-count-evidence "executable-work/002/008-verification"
                              :immutable-diff immutable :product-diff product-diff :passed? true}) "\n"))
    (prn {:unchanged-src-examples-config-skills true :target-only-protected-diff true :base-count-source-equivalence true})))
