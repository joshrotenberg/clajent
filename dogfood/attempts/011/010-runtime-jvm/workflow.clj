(ns dogfood.reuse-namespace-skills
  "Consume exact runtime-selected guidance and retain the receipts. Passive load."
  (:require [clajent.skills :as skills] [clajent.run :as run] [clajent.task :as task]
            [clajent.history :as history] [clajent.skills-example :as example]
            [clojure.edn :as edn] [clojure.java.io :as io])
  (:import [java.nio.file Files] [java.nio.file.attribute FileAttribute]))
(load-file "dogfood/workflows/integrate_pr.clj")
(def source-path *file*)
(defn -main [input-file]
  (let [{:keys [id attempt-dir catalog-root lessons previous-attempts]} (edn/read-string (slurp input-file))
        directory (io/file attempt-dir) _ (io/make-parents directory)
        _ (Files/createDirectory (.toPath directory) (make-array FileAttribute 0))
        raw (io/file directory "raw") _ (.mkdirs raw)
        save! dogfood.integrate-pr/save! sha dogfood.integrate-pr/sha
        source (slurp source-path :encoding "UTF-8") input-text (slurp input-file :encoding "UTF-8")
        _ (spit (io/file directory "workflow.clj") source :encoding "UTF-8")
        _ (spit (io/file directory "inputs.edn") input-text :encoding "UTF-8")
        selected-lessons (mapv (fn [path] (let [text (slurp path :encoding "UTF-8")]
                                           {:path path :sha256 (sha text) :text text})) lessons)
        _ (save! (io/file raw "selected-lessons.edn") selected-lessons)
        target (.getCanonicalPath (io/file ".")) before (dogfood.integrate-pr/source! target raw "target-before")
        candidate (dogfood.integrate-pr/fingerprints target)
        pins (atom []) manifest
        {:format :clajent.attempt/v1 :id id :issue 11 :phase :running :started-at (str (java.time.Instant/now))
         :target before :library before :runtime (if (System/getProperty "babashka.version") :bb :jvm)
         :previous-attempts previous-attempts
         :intent {:goal "Use actual namespace skills APIs to pin and render selected run/task guidance"
                  :workflow-path "workflow.clj" :workflow-sha256 (sha source)
                  :inputs-path "inputs.edn" :inputs-sha256 (sha input-text)}
         :selected-lessons (mapv #(dissoc % :text) selected-lessons) :skills []
         :outcome {:host :running :provider :not-invoked :acceptance :pending :integration :not-integrated}
         :bootstrap-gaps [:host-file-and-manifest-operations :caller-curated-api-index]
         :replaced-bootstrap-operation :manual-skill-selection-rendering :lessons ["lessons.md"]}
        _ (save! (io/file directory "attempt.edn") manifest)
        root (run/run! {:name id :journal-dir (.getAbsolutePath (io/file raw "events"))}
               (fn [ctx]
                 (let [loaded (task/run! ctx {:key :load-exact-guidance}
                                (fn [_] (mapv #(skills/read-catalog catalog-root % {:api-index example/api-index})
                                               '[clajent.run clajent.task])))
                       selection (task/run! ctx {:key :explicit-selection}
                                   (fn [_] (skills/select (mapv :definition loaded)
                                             {:namespaces '[clajent.task clajent.run]
                                              :operations '[clajent.task/map! clajent.run/run! clajent.task/run!]})))
                       rendered (task/run! ctx {:key :render-context}
                                  (fn [_] (skills/render selection {:max-chars 12000})))
                       _ (assert (:complete? rendered))
                       _ (spit (io/file raw "skill-context.txt") (:text rendered) :encoding "UTF-8")
                       _ (save! (io/file raw "selection.edn") selection)
                       _ (save! (io/file raw "rendered.edn") rendered)
                       _ (reset! pins
                                 (mapv (fn [i loaded pin]
                                         (let [text (slurp (:path loaded) :encoding "UTF-8")
                                               content (str "raw/skill-" i ".edn")]
                                           (assert (= (:sha256 loaded) (sha text)))
                                           (spit (io/file directory content) text :encoding "UTF-8")
                                           (assoc (select-keys pin [:id :version :namespace :operations])
                                                  :sha256 (:sha256 loaded) :definition-sha256 (:sha256 pin)
                                                  :content-ref content :rendered-ref "raw/skill-context.txt"
                                                  :rendered-sha256 (:sha256 rendered)))) (range) loaded (:pins selection)))
                       exact (skills/render selection {:max-chars (:chars rendered)})
                       bounded (skills/render selection {:max-chars (dec (:chars rendered))})
                       _ (assert (= (:text rendered) (:text exact)))
                       _ (assert (false? (:complete? bounded)))
                       _ (assert (<= (:chars bounded) (:max-chars bounded)))
                       _ (save! (io/file raw "bounded-render.edn") bounded)
                       current-targets '[clajent.run clajent.task clajent.git clajent.gh clajent.history clajent.context clajent.proc clajent.recall]
                       catalog-results (task/map! ctx {:concurrency 1}
                                         (fn [child target]
                                           (task/run! child {:key (str target)}
                                             (fn [_]
                                               (let [receipt (skills/read-catalog catalog-root target {:legacy-operations? true})]
                                                 {:namespace target :id (get-in receipt [:definition :id])
                                                  :version (get-in receipt [:definition :version])
                                                  :sha256 (:sha256 receipt) :diagnostics (:diagnostics receipt)})))) current-targets)
                       _ (assert (= candidate (dogfood.integrate-pr/fingerprints target)))]
                   {:state :runtime-guidance-verified :selection (:pins selection)
                    :rendered-context-sha256 (:sha256 rendered) :rendered-context-chars (:chars rendered)
                    :exact-budget-verified? true :whole-block-omission-verified? true
                    :catalog-results catalog-results :candidate-unchanged? true :provider-started? false})))
        _ (save! (io/file raw "root.edn") root)
        store (history/store {:root (.getAbsolutePath (io/file raw "history"))})
        record (history/run-record root) _ (history/publish! store record)
        _ (assert (= record (history/read-record store (:id record))))
        _ (save! (io/file directory "checks.edn") {:status (:status root) :value (:value root) :error (:error root)})
        _ (save! (io/file directory "attempt.edn")
                 (assoc manifest :phase :settled :finished-at (str (java.time.Instant/now)) :skills @pins
                        :history {:id (:id record) :round-trip? true}
                        :outcome {:host (:status root) :provider :not-invoked :acceptance :pending :integration :not-integrated}))]
    (prn {:attempt id :host (:status root) :runtime (:runtime manifest)})
    (assert (= :completed (:status root)) "Skills reuse failed; retain before follow-up")))
