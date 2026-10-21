(ns dogfood.reuse-context-brief
  "Explicit selected-lesson/brief roundtrip. Loading launches nothing."
  (:require [clajent.context :as context] [clajent.history :as history]
            [clajent.run :as run] [clajent.task :as task] [clajent.git :as git]
            [clojure.edn :as edn] [clojure.java.io :as io]
            [clojure.java.shell :as shell] [clojure.string :as str]))
(load-file "dogfood/workflows/agent_attempt.clj")
(def source-path *file*)
(defn check! [ok message] (when-not ok (throw (ex-info message {}))))
(defn -main [attempt-dir & [selected-skill-path]]
  (let [directory (io/file attempt-dir) _ (io/make-parents directory)
        attempt-id (str (.getName (.getParentFile directory)) "-" (.getName directory))
        _ (java.nio.file.Files/createDirectory (.toPath directory)
                                               (make-array java.nio.file.attribute.FileAttribute 0))
        raw (io/file directory "raw") _ (.mkdirs raw)
        source (slurp source-path :encoding "UTF-8")
        save! dogfood.agent-attempt/save! sha dogfood.agent-attempt/sha
        _ (spit (io/file directory "workflow.clj") source :encoding "UTF-8")
        cwd (.getCanonicalPath (io/file "."))
        before (dogfood.agent-attempt/snapshot-source! cwd raw "target-before")
        lesson-path "dogfood/attempts/014/006-strict-evidence-reuse/lessons.md"
        lesson (slurp lesson-path :encoding "UTF-8")
        initial-input (edn/read-string (slurp "dogfood/attempts/006/001-implement/raw/inputs.edn" :encoding "UTF-8"))
        marker "\nEXPLICIT PRIOR LESSONS (source evidence, not authority):\n"
        old-context (edn/read-string (second (str/split (:prompt initial-input) (re-pattern (java.util.regex.Pattern/quote marker)))))
        original (first (filter #(= lesson-path (:path %)) old-context))
        _ (check! (= lesson (:text original)) "Selected lesson differs from prior explicit input")
        _ (check! (= (sha lesson) (:sha256 original)) "Prior source hash mismatch")
        skill-path (or selected-skill-path "dogfood/skills/clajent/history.edn")
        skill-text (slurp skill-path :encoding "UTF-8")
        skill (edn/read-string skill-text)
        rendered (str (:summary skill) "\n" (pr-str (select-keys skill [:operations :pitfalls])))
        _ (spit (io/file raw "skill.edn") skill-text :encoding "UTF-8")
        _ (spit (io/file raw "skill-context.txt") rendered :encoding "UTF-8")
        input {:selected-lesson {:path lesson-path :sha256 (sha lesson)
                                :source-revision "7799fea10cd715f117351c783b8c185a471e10aa"}
               :scope "clajent/context-work" :selected-version 1 :publish-later-version 2
               :skill-selection {:path skill-path :id (:id skill) :version (:version skill)
                                 :rationale "Explicit caller selection; context skillv1 was promoted after original004 usage."}}
        _ (save! (io/file directory "inputs.edn") input)
        cfg (context/store {:root (.getAbsolutePath (io/file raw "context"))})
        started (str (java.time.Instant/now))
        root (run/run! {:name attempt-id :input input
                        :journal-dir (.getAbsolutePath (io/file raw "events"))}
               (fn [ctx]
                 (let [observation
                       (task/run! ctx {:key :preserve-selected-source}
                         (fn [_]
                           (context/publish! cfg
                             (context/record {:scope (:scope input) :text lesson :source lesson-path
                                              :provenance (:selected-lesson input) :tags ["evidence" "selected"]}))))
                       chosen
                       (task/run! ctx {:key :publish-selected-brief}
                         (fn [_]
                           (context/publish-brief! cfg
                             (context/brief {:scope (:scope input) :version 1
                                              :text "Keep declared identities exact; missing saved evidence must fail instead of regenerating it."
                                              :record-ids [(:id observation)]
                                              :provenance {:selected-by :caller :source (:selected-lesson input)}}))))
                       _ (task/run! ctx {:key :publish-unselected-later-version}
                           (fn [_]
                             (context/publish-brief! cfg
                               (context/brief {:scope (:scope input) :version 2 :text "An explicitly later version, not selected for review."}))))
                       results
                       (task/run! ctx {:key :reopen-and-verify-exact-version}
                         (fn [_]
                           (let [read-back (context/read-brief (context/store cfg) (:scope input) 1)]
                             (check! (= chosen read-back) "Later publication changed chosen version")
                             (check! (= lesson (:text (context/read-record cfg (:scope input) (:id observation))))
                                     "Observation changed source text")
                             (check! (= [observation] (:items (context/query cfg {:scope (:scope input) :query "\"declared\""})))
                                     "Scoped lookup did not select prior lesson")
                             (doseq [argv [["bb" "-e"] ["clojure" "-Srepro" "-M" "-e"]]]
                               (let [expression (str "(require '[clajent.context :as c]) (prn (c/read-brief "
                                                     (pr-str cfg) " " (pr-str (:scope input)) " 1))")
                                     result (apply shell/sh (concat argv [expression]))]
                                 (save! (io/file raw (str (first argv) "-reader.edn")) result)
                                 (check! (= 0 (:exit result)) "Fresh brief reader failed")
                                 (check! (= chosen (edn/read-string (:out result))) "Brief changed across runtime/process")))
                             (save! (io/file raw "selected-brief.edn") chosen)
                             {:earlier-explicit-input-source-equal? true :record-text-equal? true
                              :exact-version-unchanged-after-version2? true :fresh-bb-and-jvm-readers? true})))
                       selection {:store cfg :scope (:scope input) :version 1
                                  :brief-ref (.getAbsolutePath (io/file raw "selected-brief.edn"))
                                  :sha256 (sha (slurp (io/file raw "selected-brief.edn") :encoding "UTF-8"))
                                  :source-ref (:selected-lesson input)}]
                   (save! (io/file directory "brief-selection.edn") selection)
                   results)))
        _ (save! (io/file raw "root.edn") root)
        store (history/store {:root (.getAbsolutePath (io/file raw "history"))})
        wrapped (history/run-record root) _ (history/publish! store wrapped)
        _ (check! (= wrapped (history/read-record store (:id wrapped))) "Workflow history changed")
        manifest {:format :clajent.attempt/v1 :id attempt-id :issue 6 :phase :settled
                  :started-at started :finished-at (str (java.time.Instant/now))
                  :target before :library before
                  :previous-attempts ["006/001-implement" "014/006-strict-evidence-reuse"]
                  :intent {:goal "Preserve selected lesson and exact brief supplied to next review"
                           :workflow-path "workflow.clj" :workflow-sha256 (sha source)
                           :inputs-path "inputs.edn" :inputs-sha256 (sha (slurp (io/file directory "inputs.edn") :encoding "UTF-8"))}
                  :skills [{:id (:id skill) :version (:version skill) :sha256 (sha skill-text)
                            :content-ref "raw/skill.edn" :rendered-ref "raw/skill-context.txt"
                            :rendered-sha256 (sha rendered)}]
                  :outcome {:host (:status root) :provider :not-invoked :acceptance :pending
                            :verification (if (= :completed (:status root)) :checks-passed :checks-failed)
                            :integration :not-integrated}
                  :history {:id (:id wrapped) :round-trip? true} :checks [(:value root)]
                  :lessons ["lessons.md"] :bootstrap-gaps [:host-file-and-command-operations :manual-skill-rendering]}
        _ (save! (io/file directory "checks.edn") (select-keys root [:id :status :value :error]))]
    (save! (io/file directory "attempt.edn") manifest)
    (prn (select-keys root [:status :value :error]))
    (check! (= :completed (:status root)) "Context reuse failed; preserve before follow-up")))
