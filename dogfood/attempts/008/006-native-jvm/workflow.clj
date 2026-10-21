(ns dogfood.reuse-native-recall
  "Prove a caller-selected native hit against its original JSON record. Passive load."
  (:require [clajent.recall :as recall] [clajent.run :as run] [clajent.task :as task]
            [clajent.history :as history] [clajent.internal.strict-json :as json]
            [clojure.java.io :as io] [clojure.edn :as edn] [clojure.string :as str])
  (:import [java.nio.file Files] [java.nio.file.attribute FileAttribute]))
(load-file "dogfood/workflows/integrate_pr.clj")
(def source-path *file*)
(defn -main [input-file]
  (let [{:keys [id attempt-dir selected-file expected-id query prior-lesson skill-path] :as input}
        (edn/read-string (slurp input-file :encoding "UTF-8"))
        directory (io/file attempt-dir) _ (io/make-parents directory)
        _ (Files/createDirectory (.toPath directory) (make-array FileAttribute 0))
        raw (io/file directory "raw") _ (.mkdirs raw)
        save! dogfood.integrate-pr/save! sha dogfood.integrate-pr/sha
        workflow (slurp source-path :encoding "UTF-8") input-text (slurp input-file :encoding "UTF-8")
        _ (spit (io/file directory "workflow.clj") workflow :encoding "UTF-8")
        _ (spit (io/file raw "inputs.edn") input-text :encoding "UTF-8")
        _ (save! (io/file directory "inputs.edn") {:goal :verify-selected-native-archive
                                                  :input-sha256 (sha input-text) :raw-ref "raw/inputs.edn"})
        skill-text (slurp skill-path :encoding "UTF-8") skill (edn/read-string skill-text)
        context (str (:summary skill) "\n" (pr-str (select-keys skill [:operations :pitfalls])))
        _ (spit (io/file raw "skill.edn") skill-text :encoding "UTF-8")
        _ (spit (io/file raw "skill-context.txt") context :encoding "UTF-8")
        lesson (slurp prior-lesson :encoding "UTF-8")
        _ (spit (io/file raw "selected-lesson.md") lesson :encoding "UTF-8")
        target (.getCanonicalPath (io/file ".")) before (dogfood.integrate-pr/source! target raw "target-before")
        candidate (dogfood.integrate-pr/fingerprints target)
        manifest {:format :clajent.attempt/v1 :id id :issue 8 :phase :running
                  :started-at (str (java.time.Instant/now)) :target before :library before
                  :runtime (if (System/getProperty "babashka.version") :bb :jvm)
                  :previous-attempts ["007/016-review" "008/003-focused" "008/004-verification"]
                  :intent {:goal "Verify a selected native recall hit against original local evidence"
                           :workflow-path "workflow.clj" :workflow-sha256 (sha workflow)
                           :inputs-path "raw/inputs.edn" :inputs-sha256 (sha input-text)}
                  :skills [{:id (:id skill) :version (:version skill) :sha256 (sha skill-text)
                            :content-ref "raw/skill.edn" :rendered-ref "raw/skill-context.txt"
                            :rendered-sha256 (sha context)}]
                  :selected-lessons [{:path prior-lesson :sha256 (sha lesson) :content-ref "raw/selected-lesson.md"}]
                  :outcome {:host :running :provider :not-invoked :acceptance :pending :integration :not-integrated}
                  :bootstrap-gaps [:caller-selected-native-file :host-file-and-manifest-operations :manual-skill-rendering]
                  :lessons ["lessons.md"]}
        _ (save! (io/file directory "attempt.edn") manifest)
        root (run/run! {:name id :journal-dir (.getAbsolutePath (io/file raw "events"))}
               (fn [ctx]
                 (assert (<= (.length (io/file selected-file)) 1048576) "Selected original exceeds proof budget")
                 (let [original (slurp selected-file :encoding "UTF-8")
                       _ (spit (io/file raw "selected-native.jsonl") original :encoding "UTF-8")
                       config (recall/archive {:roots [{:provider :claude :path selected-file}]})
                       bounds {:max-scan-bytes 1048576 :max-file-bytes 1048576 :max-record-bytes 262144
                               :max-records 100 :max-entries 1 :max-files 1 :limit 4 :max-chars 1000}
                       lookup (task/run! ctx {:key :exact-native-lookup}
                                (fn [_] (recall/find-session config {:provider :claude :id expected-id} bounds)))
                       _ (save! (io/file raw "lookup.edn") lookup)
                       _ (assert (= :found (:state lookup)))
                       hits (task/run! ctx {:key :search-native-evidence}
                              (fn [_] (recall/search config query bounds)))
                       _ (save! (io/file raw "search.edn") hits)
                       hit (first (:items hits)) _ (assert (:complete? hits)) _ (assert hit)
                       reference (:session hit) _ (assert (= expected-id (:id reference)))
                       window (task/run! ctx {:key :selected-transcript}
                                (fn [_] (recall/transcript config reference (assoc bounds :limit 1))))
                       _ (save! (io/file raw "transcript.edn") window)
                       _ (assert (:complete? window))
                       line (nth (str/split-lines original) (dec (get-in hit [:source :line])))
                       record (json/read-document line) source (get-in record ["message" "content"])
                       _ (assert (= "user" (get record "type")))
                       _ (assert (string? source)) _ (assert (str/includes? source (:text hit)))
                       _ (assert (= expected-id (get record "sessionId")))
                       _ (assert (= original (slurp selected-file :encoding "UTF-8")))
                       _ (assert (= candidate (dogfood.integrate-pr/fingerprints target)))]
                   {:state :native-evidence-verified :runtime (if (System/getProperty "babashka.version") :bb :jvm)
                    :original-sha256 (sha original) :query-sha256 (sha query) :excerpt-sha256 (sha (:text hit))
                    :line (get-in hit [:source :line]) :item (get-in hit [:source :item])
                    :exact-session-identity? true :excerpt-in-original-record? true
                    :original-unchanged? true :candidate-unchanged? true :scanned (:scanned hits)})))
        _ (save! (io/file raw "root.edn") root)
        store (history/store {:root (.getAbsolutePath (io/file raw "history"))})
        record (history/run-record root) _ (history/publish! store record)
        _ (assert (= record (history/read-record store (:id record))))
        _ (save! (io/file directory "checks.edn") {:status (:status root) :value (:value root) :error (:error root)})
        _ (save! (io/file directory "attempt.edn")
                 (assoc manifest :phase :settled :finished-at (str (java.time.Instant/now))
                        :history {:id (:id record) :round-trip? true}
                        :outcome {:host (:status root) :provider :not-invoked :acceptance :pending :integration :not-integrated}))]
    (prn {:attempt id :host (:status root) :runtime (:runtime manifest)})
    (assert (= :completed (:status root)) "Native evidence attempt failed; retain without replay")))
