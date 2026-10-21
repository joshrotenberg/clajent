(ns dogfood.reuse-schedule-restore
  "Controlled real controller exit/restore through public run/task/process APIs."
  (:require [clajent.skills :as skills] [clajent.run :as run] [clajent.task :as task]
            [clajent.history :as history] [clojure.edn :as edn] [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.nio.file Files] [java.nio.file.attribute FileAttribute]))
(load-file "dogfood/workflows/integrate_pr.clj")
(def source-path *file*)
(defn -main [input-file]
  (let [{:keys [id attempt-dir runtime lessons previous-attempts skill-paths]} (edn/read-string (slurp input-file))
        target (.getCanonicalPath (io/file ".")) directory (io/file attempt-dir)
        _ (io/make-parents directory) _ (Files/createDirectory (.toPath directory) (make-array FileAttribute 0))
        raw (io/file directory "raw") _ (.mkdirs raw)
        save! dogfood.integrate-pr/save! sha dogfood.integrate-pr/sha
        source (slurp source-path :encoding "UTF-8") fixture-path "dogfood/workflows/schedule_restart_fixture.clj"
        fixture (slurp fixture-path :encoding "UTF-8")
        _ (spit (io/file directory "workflow.clj") source :encoding "UTF-8")
        _ (spit (io/file directory "fixture.clj") fixture :encoding "UTF-8")
        _ (spit (io/file directory "inputs.edn") (slurp input-file :encoding "UTF-8") :encoding "UTF-8")
        selected (mapv (fn [path] (let [text (slurp path :encoding "UTF-8")] {:path path :sha256 (sha text) :text text})) lessons)
        _ (save! (io/file raw "selected-lessons.edn") selected)
        loaded (mapv #(skills/read-file (.getCanonicalPath (io/file %)) {:legacy-operations? true})
                     (or skill-paths ["dogfood/skills/clajent/task.edn" "dogfood/skills/clajent/proc.edn" "dogfood/skills/clajent/skills.edn"]))
        selection (skills/select (mapv :definition loaded) {:namespaces (mapv (comp :namespace :definition) loaded)})
        rendered (skills/render selection {:max-chars 32000}) _ (assert (:complete? rendered))
        _ (spit (io/file raw "skill-context.txt") (:text rendered) :encoding "UTF-8")
        _ (save! (io/file raw "guidance.edn") {:loaded loaded :selection selection :rendered rendered})
        ;; Match pins by namespace, never positional order: selection sorts them.
        by-ns (into {} (map (juxt :namespace identity) (:pins selection)))
        pins (mapv (fn [i item]
                     (let [d (:definition item) pin (get by-ns (:namespace d)) content (str "raw/skill-" i ".edn")
                           text (slurp (:path item) :encoding "UTF-8")]
                       (assert (= (:sha256 item) (sha text)))
                       (spit (io/file directory content) text :encoding "UTF-8")
                       (assoc (select-keys pin [:id :version :namespace :operations]) :sha256 (:sha256 item)
                              :definition-sha256 (:sha256 pin) :content-ref content
                              :rendered-ref "raw/skill-context.txt" :rendered-sha256 (:sha256 rendered)))) (range) loaded)
        before (dogfood.integrate-pr/source! target raw "target-before") candidate (dogfood.integrate-pr/fingerprints target)
        manifest {:format :clajent.attempt/v1 :id id :issue 9 :phase :running :started-at (str (java.time.Instant/now))
                  :target before :library before :previous-attempts previous-attempts :runtime runtime
                  :intent {:goal "Verify real owner-process exit and passive restoration in a new process"
                           :workflow-path "workflow.clj" :workflow-sha256 (sha source)
                           :inputs-path "inputs.edn" :inputs-sha256 (sha (slurp input-file))
                           :fixture-path "fixture.clj" :fixture-sha256 (sha fixture)}
                  :skills pins :selected-lessons (mapv #(dissoc % :text) selected)
                  :guidance-renderer :clajent.skills :bootstrap-gaps [:host-file-and-manifest-operations]
                  :outcome {:host :running :provider :not-invoked :acceptance :pending :integration :not-integrated}
                  :lessons ["lessons.md"]}
        _ (save! (io/file directory "attempt.edn") manifest)
        root (run/run! {:name id :journal-dir (.getAbsolutePath (io/file raw "events"))}
               (fn [ctx]
                 (let [receipts
                       (mapv (fn [phase]
                               (let [expr (str "(load-file " (pr-str fixture-path) ") (dogfood.schedule-restart-fixture/-main "
                                               (pr-str phase) " " (pr-str (.getAbsolutePath raw)) ")")
                                     argv (if (= :bb runtime) ["bb" "-e" expr]
                                            ["clojure" "-Srepro" "-Sdeps" "{:paths [\"src\" \"test\" \"examples\"]}" "-M" "-e" expr])
                                     result (task/process! ctx {:key phase} {:argv argv :cwd target :deadline-ms 60000
                                                                          :stdout-limit-bytes 1048576 :stderr-limit-bytes 1048576 :drain-ms 2000})
                                     _ (save! (io/file raw (str phase "-process.edn")) result)
                                     facts (when (= 0 (get-in result [:process :exit-code]))
                                             (edn/read-string (last (str/split-lines (get-in result [:stdout :text])))))
                                     passed? (and (= :completed (:status result)) (= 0 (get-in result [:process :exit-code]))
                                                  (= runtime (:runtime facts)) (not (get-in result [:process :alive?]))
                                                  (every? #(and (get-in result [% :eof?]) (not (get-in result [% :truncated?]))) [:stdout :stderr]))
                                     receipt {:phase phase :facts facts :passed? passed? :process (:process result)
                                              :cleanup (:cleanup result) :stdout (dissoc (:stdout result) :text) :stderr (dissoc (:stderr result) :text)}]
                                 (save! (io/file directory (str phase ".edn")) receipt)
                                 (assert passed? "Fixture child failed; retain without replay") receipt)) ["write" "read"])
                       _ (assert (not= (get-in receipts [0 :process :pid]) (get-in receipts [1 :process :pid])))
                       _ (assert (= candidate (dogfood.integrate-pr/fingerprints target)))]
                   {:state :controlled-restart-verified :phases receipts :candidate-unchanged? true
                    :old-owner-exited-before-restore? true :unknown-preserved? true :no-restored-launch? true
                    :guidance-context-sha256 (:sha256 rendered) :guidance-chars (:chars rendered)})))
        _ (save! (io/file raw "root.edn") root)
        cfg (history/store {:root (.getAbsolutePath (io/file raw "history"))}) record (history/run-record root)
        _ (history/publish! cfg record) _ (assert (= record (history/read-record cfg (:id record))))
        _ (save! (io/file directory "checks.edn") {:status (:status root) :value (:value root) :error (:error root)})
        _ (save! (io/file directory "attempt.edn") (assoc manifest :phase :settled :finished-at (str (java.time.Instant/now))
                                                       :history {:id (:id record) :round-trip? true}
                                                       :outcome {:host (:status root) :provider :not-invoked :acceptance :pending :integration :not-integrated}))]
    (prn {:attempt id :runtime runtime :host (:status root)})
    (assert (= :completed (:status root)) "Restart attempt failed; inspect without automatic replay")))
