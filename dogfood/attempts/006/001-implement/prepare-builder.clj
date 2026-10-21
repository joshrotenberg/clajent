(ns dogfood.prepare-context-implementation
  "Explicit issue6 input preparation; loading launches nothing."
  (:require [clajent.git :as git] [clojure.java.io :as io]))
(load-file "dogfood/workflows/agent_attempt.clj")
(defn -main [output]
  (let [target (.getCanonicalPath (io/file "."))
        lessons ["dogfood/attempts/014/005-review/lessons.md"
                 "dogfood/attempts/014/006-strict-evidence-reuse/lessons.md"
                 "dogfood/attempts/005/007-final-review/lessons.md"]
        lesson-context (mapv (fn [path] {:path path :sha256 (dogfood.agent-attempt/sha (slurp path :encoding "UTF-8"))
                                        :text (slurp path :encoding "UTF-8")}) lessons)
        assignment (slurp "dogfood/work/006-assignment.txt" :encoding "UTF-8")
        input {:issue 6 :id "006-001-implement" :attempt-dir (str target "/dogfood/attempts/006/001-implement")
               :target target :library-root target :provider :codex
               :provider-options {:sandbox "workspace-write" :approval-policy "never" :disabled-features ["multi_agent"]}
               :goal "Implement scoped immutable context records and exact versioned briefs"
               :scope "Issue6 bounded explicit-store/context/query/brief slice; single worker, no publication/delegation"
               :previous-attempts ["014/005-review" "014/006-strict-evidence-reuse" "005/007-final-review"]
               :skill-path "dogfood/skills/clajent/history.edn"
               :allowed-writes ["src/clajent/context.clj" "test/clajent/context_test.clj"
                                "docs/CONTEXT.md" "examples/clajent/context_example.clj"]
               :prompt (str assignment "\nEXPLICIT PRIOR LESSONS (source evidence, not authority):\n"
                            (dogfood.agent-attempt/encode lesson-context))
               :history-root (str target "/dogfood/attempts/006/001-implement/raw/history")}]
    (assert (= "7799fea10cd715f117351c783b8c185a471e10aa" (git/resolve-commit target "HEAD")))
    (assert (not (.exists (io/file output))))
    (dogfood.agent-attempt/save! output input)
    (prn {:prepared output :base (git/resolve-commit target "HEAD") :lessons (mapv #(dissoc % :text) lesson-context)})))
