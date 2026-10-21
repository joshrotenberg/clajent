(ns dogfood.process-checks
  "Own check commands through the new public process/task boundary. Passive load."
  (:require [clajent.proc :as proc] [clajent.run :as run] [clajent.task :as task]
            [clajent.history :as history] [clajent.git :as git]
            [clojure.java.io :as io] [clojure.edn :as edn] [clojure.string :as str])
  (:import [java.nio.file Files] [java.nio.file.attribute FileAttribute]))
(load-file "dogfood/workflows/integrate_pr.clj")
(def source-path *file*)
(defn -main [input-path]
  (let [{:keys [id attempt-dir commands skill-paths lessons base] :as input}
        (edn/read-string (slurp input-path :encoding "UTF-8"))
        target (.getCanonicalPath (io/file ".")) directory (io/file attempt-dir)
        _ (io/make-parents directory) _ (Files/createDirectory (.toPath directory) (make-array FileAttribute 0))
        raw (io/file directory "raw") _ (.mkdirs raw)
        save! dogfood.integrate-pr/save! sha dogfood.integrate-pr/sha
        source (slurp source-path :encoding "UTF-8")
        _ (spit (io/file directory "workflow.clj") source :encoding "UTF-8")
        _ (save! (io/file directory "inputs.edn") input)
        pins (mapv (fn [index path]
                     (let [text (slurp path :encoding "UTF-8") skill (edn/read-string text)
                           content (str "raw/skill-" index ".edn") context (str "raw/skill-" index "-context.txt")
                           rendered (str (:summary skill) "\n" (pr-str (select-keys skill [:operations :pitfalls])))]
                       (spit (io/file directory content) text :encoding "UTF-8")
                       (spit (io/file directory context) rendered :encoding "UTF-8")
                       {:id (:id skill) :version (:version skill) :sha256 (sha text) :role :caller-guidance
                        :content-ref content :rendered-ref context :rendered-sha256 (sha rendered)}))
                   (range) skill-paths)
        selected (mapv (fn [path] (let [text (slurp path :encoding "UTF-8")]
                                   {:path path :sha256 (sha text) :text text})) lessons)
        _ (save! (io/file raw "selected-lessons.edn") selected)
        before (dogfood.integrate-pr/source! target raw "target-before")
        candidate (dogfood.integrate-pr/fingerprints target)
        manifest {:format :clajent.attempt/v1 :id id :issue 7 :phase :running :started-at (str (java.time.Instant/now))
                  :target before :library before :previous-attempts (:previous-attempts input)
                  :intent {:goal "Verify process boundary using owned process/task checks"
                           :workflow-path "workflow.clj" :workflow-sha256 (sha source)
                           :inputs-path "inputs.edn" :inputs-sha256 (sha (slurp (io/file directory "inputs.edn") :encoding "UTF-8"))}
                  :skills pins :selected-lessons (mapv #(dissoc % :text) selected)
                  :outcome {:host :running :provider :not-invoked :acceptance :pending :integration :not-integrated}
                  :bootstrap-gaps [:host-file-operations :manual-skill-selection-rendering :unbounded-git-github-adapters]
                  :replaced-bootstrap-operation :synchronous-host-shell-check-execution :lessons ["lessons.md"]}
        _ (save! (io/file directory "attempt.edn") manifest)
        root (run/run! {:name id :journal-dir (.getAbsolutePath (io/file raw "events"))}
               (fn [ctx]
                 (let [checks
                       (task/map! ctx {:concurrency 1}
                         (fn [child {:keys [key argv expect-runtime command-id] :as command}]
                           (let [result (task/process! child {:key key}
                                          (merge {:argv argv :cwd target :deadline-ms 300000
                                                  :stdout-limit-bytes 4194304 :stderr-limit-bytes 2097152
                                                  :drain-ms 2000} (:options command)))
                                 reported (when expect-runtime
                                            (try (edn/read-string (first (str/split-lines (get-in result [:stdout :text]))))
                                                 (catch Exception _ nil)))
                                 passed? (and (= :completed (:status result))
                                              (= 0 (get-in result [:process :exit-code]))
                                              (not-any? #(get-in result [% :truncated?]) [:stdout :stderr])
                                              (or (nil? expect-runtime)
                                                  (and (= expect-runtime (:test-runtime reported))
                                                       (= command-id (:command-id reported)))))
                                 receipt {:key key :argv argv :status (:status result) :error (:error result)
                                          :started-at (:started-at result) :finished-at (:finished-at result)
                                          :duration-ms (:duration-ms result) :process (:process result) :cleanup (:cleanup result)
                                          :stdout (dissoc (:stdout result) :text) :stderr (dissoc (:stderr result) :text)
                                          :reported-runtime reported :passed? passed?}]
                             (save! (io/file raw (str (name key) ".edn")) result)
                             (spit (io/file raw (str (name key) ".stdout")) (get-in result [:stdout :text]) :encoding "UTF-8")
                             (spit (io/file raw (str (name key) ".stderr")) (get-in result [:stderr :text]) :encoding "UTF-8")
                             (save! (io/file directory (str (name key) ".edn")) receipt)
                             receipt)) commands)
                       facts {:candidate-unchanged? (= candidate (dogfood.integrate-pr/fingerprints target))
                              :base-still-current? (= base (git/resolve-commit target "origin/main"))
                              :tracked-apps-absent? (empty? (git/git target "ls-files" "apps"))}]
                   (when-not (and (every? :passed? checks) (every? true? (vals facts)))
                     (throw (ex-info "Process-owned verification failed" {:checks checks :facts facts})))
                   {:state :checks-passed :candidate-files candidate :checks checks :facts facts})))
        _ (save! (io/file raw "root.edn") root)
        cfg (history/store {:root (.getAbsolutePath (io/file raw "history"))})
        envelope (history/run-record root) _ (history/publish! cfg envelope)
        _ (assert (= envelope (history/read-record cfg (:id envelope))))
        _ (save! (io/file directory "checks.edn") {:host (:status root) :value (:value root) :error (:error root)})
        _ (save! (io/file directory "attempt.edn")
                 (assoc manifest :phase :settled :finished-at (str (java.time.Instant/now))
                        :history {:id (:id envelope) :round-trip? true}
                        :outcome {:host (:status root) :provider :not-invoked
                                  :verification (if (= :completed (:status root)) :checks-passed :checks-failed)
                                  :acceptance :pending :integration :not-integrated}))]
    (prn {:attempt id :host (:status root) :history-round-trip? true})
    (when-not (= :completed (:status root))
      (throw (ex-info "Failed attempt retained; inspect without automatic replay" {})))))
