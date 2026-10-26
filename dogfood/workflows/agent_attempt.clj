(ns dogfood.agent-attempt
  "Explicit single-turn dogfooding runner. Loading this file launches nothing."
  (:require [clajent.core :as agent]
            [clajent.git :as git]
            [clajent.run :as run]
            [clajent.task :as task]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell])
  (:import (java.security MessageDigest)
           (java.time Instant)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def source-path *file*)
(defn now [] (str (Instant/now)))
(defn sha [text]
  (apply str (map #(format "%02x" (bit-and 255 %))
                  (.digest (MessageDigest/getInstance "SHA-256")
                           (.getBytes ^String text "UTF-8")))))
(defn encode [value]
  (binding [*print-length* nil *print-level* nil *print-meta* false *print-dup* false]
    (pr-str value)))
(defn save! [file value]
  (io/make-parents file)
  (spit file (str (encode value) "\n") :encoding "UTF-8"))
(defn read! [file] (edn/read-string {:readers {}} (slurp file :encoding "UTF-8")))

(defn snapshot-source! [cwd raw name]
  (let [status (git/status cwd)
        patch (git/git cwd "diff" "HEAD" "--")]
    (save! (io/file raw (str name "-status.edn")) status)
    (spit (io/file raw (str name ".patch")) patch :encoding "UTF-8")
    {:revision (git/resolve-commit cwd "HEAD")
     :dirty? (boolean (or (seq (:changes status)) (seq (:untracked status))))
     :patch-sha256 (sha patch)}))

(defn candidate! [cwd paths raw]
  (let [files (mapv (fn [path]
                      (let [file (io/file cwd path)]
                        (if (.isFile file)
                          (let [text (slurp file :encoding "UTF-8")]
                            {:path path :sha256 (sha text) :content text})
                          {:path path :missing? true}))) paths)
        text (encode files)]
    (spit (io/file raw "candidate-files.edn") text :encoding "UTF-8")
    (mapv #(dissoc % :content) files)))

(defn guidance-pin [skill skill-text context runtime-guidance]
  (cond-> {:id (:id skill) :version (:version skill)
           :sha256 (sha skill-text) :content-ref "raw/skill.edn"
           :rendered-sha256 (sha context) :rendered-ref "raw/skill-context.txt"}
    runtime-guidance (assoc :definition-sha256 (get-in runtime-guidance [:selection :pins 0 :sha256])
                            :operations (get-in runtime-guidance [:selection :pins 0 :operations]))))

(defn -main [input-file]
  (let [{:keys [issue id attempt-dir target library-root provider provider-options
                prompt goal scope previous-attempts skill-path allowed-writes
                history-root guidance-renderer guidance-max-chars model timeout-ms] :as input} (read! input-file)
        directory (io/file attempt-dir)
        _ (io/make-parents directory)
        _ (Files/createDirectory (.toPath directory) (make-array FileAttribute 0))
        raw (io/file directory "raw")
        _ (.mkdirs raw)
        source (slurp source-path :encoding "UTF-8")
        input-text (slurp input-file :encoding "UTF-8")
        skill-text (slurp skill-path :encoding "UTF-8")
        skill (edn/read-string skill-text)
        _ (assert (#{nil :clajent.skills} guidance-renderer) "Unsupported guidance renderer")
        runtime-guidance
        (when (= :clajent.skills guidance-renderer)
          (let [loaded ((requiring-resolve 'clajent.skills/read-file) (.getCanonicalPath (io/file skill-path)))
                _ (assert (= (sha skill-text) (:sha256 loaded)))
                selected ((requiring-resolve 'clajent.skills/select) [(:definition loaded)]
                          {:namespaces [(:namespace skill)]})
                rendered ((requiring-resolve 'clajent.skills/render) selected
                          {:max-chars (or guidance-max-chars 12000)})]
            (assert (:complete? rendered) "Selected guidance did not fit; no provider call")
            {:selection selected :rendered rendered}))
        context (if runtime-guidance (get-in runtime-guidance [:rendered :text])
                  (str (:summary skill) "\n" (encode (select-keys skill [:operations :pitfalls])) "\n"))
        request (cond-> {:provider provider :cwd target
                 :prompt (str prompt "\n\nExplicitly selected library guidance:\n" context)
                 :provider-options provider-options}
                  model (assoc :model model)
                  timeout-ms (assoc :timeout-ms timeout-ms))
        manifest-file (io/file directory "attempt.edn")
        executable (name provider)
        version (shell/sh executable "--version")
        started (now)
        target-before (snapshot-source! target raw "target-before")
        library-before (snapshot-source! library-root raw "library-before")
        manifest (atom {:format :clajent.attempt/v1 :id id :issue (or issue 5)
                        :previous-attempts (vec previous-attempts)
                        :phase :prepared :started-at started :finished-at nil
                        :intent {:goal goal :scope scope :workflow-path "workflow.clj"
                                 :workflow-sha256 (sha source)
                                 :inputs-path "raw/inputs.edn" :inputs-sha256 (sha input-text)}
                        :target target-before :library library-before
                        :review-binding (:review-binding input)
                        :runtime {:kind (if (System/getProperty "babashka.version") :bb :jvm)
                                  :version (or (System/getProperty "babashka.version")
                                               (clojure-version))
                                  :platform (System/getProperty "os.name")}
                        :executions [{:task-path [id] :kind :agent :provider provider
                                      :binary-identity {:command executable
                                                        :version-exit (:exit version)
                                                        :version (.trim ^String (:out version))}
                                      :requested (select-keys request [:model])
                                      :requested-options provider-options
                                      :observed {:model nil :effort nil}
                                      :status :not-started :result-ref "raw/provider.edn"}]
                        :skills [(guidance-pin skill skill-text context runtime-guidance)]
                        :outcome {:host :not-started :provider :not-started
                                  :acceptance :not-evaluated :integration :not-integrated}
                        :checks [] :artifacts {:raw "raw/"}
                        :bootstrap-gaps (cond-> [:manual-edn-recording :host-file-and-command-operations]
                                          (not runtime-guidance) (conj :manual-skill-selection-rendering))
                        :guidance-renderer guidance-renderer
                        :lessons []})]
    (spit (io/file directory "workflow.clj") source :encoding "UTF-8")
    (spit (io/file raw "inputs.edn") input-text :encoding "UTF-8")
    (spit (io/file raw "skill.edn") skill-text :encoding "UTF-8")
    (spit (io/file raw "skill-context.txt") context :encoding "UTF-8")
    (when runtime-guidance (save! (io/file raw "runtime-guidance.edn") runtime-guidance))
    (save! (io/file directory "inputs.edn") {:goal goal :scope scope :provider provider
                                            :allowed-writes allowed-writes})
    (save! manifest-file @manifest)
    (try
      (save! (io/file raw "request-plan.edn") (agent/plan request))
      (catch Throwable error
        (save! manifest-file (swap! manifest assoc :phase :rejected :finished-at (now)
                                   :prelaunch-error {:class (.getName (class error))
                                                     :message (.getMessage error)}))
        (throw error)))
    (println (encode {:attempt id :status :prepared :provider provider}))
    (flush)
    (let [event-count (atom 0)
          events-file (io/file raw "observer-events.edn")
          observer (fn [event]
                     (swap! event-count inc)
                     (spit events-file (str (encode event) "\n") :append true :encoding "UTF-8"))
          handle (run/start! {:name id :input {:goal goal}
                              :journal-dir (.getAbsolutePath (io/file raw "events"))}
                             #(task/agent! % {:key id} request {:on-event observer}))]
      (save! manifest-file (swap! manifest assoc :phase :running))
      (let [root @handle
            result (:value root)
            files (candidate! target allowed-writes raw)]
        (save! (io/file raw "root.edn") root)
        (save! (io/file raw "provider.edn") result)
        (snapshot-source! target raw "target-after")
        (swap! manifest assoc :phase :settled :finished-at (now)
               :candidate-files files
               :outcome {:host (:status root) :provider (:status result)
                         :acceptance :pending :integration :not-integrated}
               :artifacts {:raw "raw/" :root "raw/root.edn" :results "raw/provider.edn"
                           :journal (:journal root) :candidate-files "raw/candidate-files.edn"
                           :observer-events "raw/observer-events.edn" :observer-count @event-count})
        (swap! manifest update-in [:executions 0]
               merge (select-keys result [:status :run-id :session :usage :cost-usd :duration-ms]))
        (save! manifest-file @manifest)
        (when history-root
          (let [store ((requiring-resolve 'clajent.history/store) {:root history-root})
                record ((requiring-resolve 'clajent.history/run-record) root)
                published ((requiring-resolve 'clajent.history/publish!) store record)
                read-back ((requiring-resolve 'clajent.history/read-record) store (:id record))]
            (when-not (= record published read-back)
              (throw (ex-info "History did not preserve the completed workflow" {})))
            (swap! manifest assoc :history {:id (:id record) :round-trip? true
                                            :record-sha256 (sha (encode read-back))})))
        (save! manifest-file @manifest)
        (println (encode {:attempt id :host (:status root) :provider (:status result)
                          :observed-events @event-count :history (:history @manifest)}))
        (flush)
        (when-not (and (= :completed (:status root)) (= :completed (:status result)))
          (throw (ex-info "Attempt did not complete; preserve it before any follow-up"
                          {:attempt id :host (:status root) :provider (:status result)})))))))
