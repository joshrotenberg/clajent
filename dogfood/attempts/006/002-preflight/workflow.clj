(ns dogfood.integrate-pr
  "Explicit selected-PR reconciliation/check workflow. Loading launches nothing."
  (:require [clajent.git :as git] [clajent.gh :as gh]
            [clajent.run :as run] [clajent.task :as task]
            [clajent.history :as history]
            [clojure.java.io :as io] [clojure.java.shell :as shell]
            [clojure.edn :as edn] [clojure.string :as str])
  (:import [java.nio.file Files] [java.nio.file.attribute FileAttribute]
           [java.security MessageDigest] [java.time Instant]))

(def source-path *file*)
(defn sha [text]
  (apply str (map #(format "%02x" (bit-and 255 %))
                  (.digest (MessageDigest/getInstance "SHA-256")
                           (.getBytes ^String text "UTF-8")))))
(defn save! [file value]
  (io/make-parents file)
  (spit file (binding [*print-length* nil *print-level* nil]
               (str (pr-str value) "\n")) :encoding "UTF-8"))
(defn source! [cwd raw label]
  (let [status (git/status cwd) patch (git/git cwd "diff" "HEAD" "--")]
    (save! (io/file raw (str label "-status.edn")) status)
    (spit (io/file raw (str label ".patch")) patch :encoding "UTF-8")
    {:root cwd :revision (git/resolve-commit cwd "HEAD")
     :dirty? (boolean (or (seq (:changes status)) (seq (:untracked status))))
     :patch-sha256 (sha patch) :untracked (:untracked status)}))
(defn fingerprints [target]
  (into (sorted-map)
        (for [path (remove str/blank?
                           (str/split (git/git target "ls-files" "-z" "--" "src" "test"
                                               "examples" "deps.edn" "bb.edn") #"\u0000"))]
          [path (sha (slurp (io/file target path) :encoding "UTF-8"))])))

(defn -main [input-path]
  (let [{:keys [id attempt-dir target library-root phase base previous-attempts skill-path commands issue pull-request]
         :as input} (edn/read-string (slurp input-path))
        directory (io/file attempt-dir) _ (io/make-parents directory)
        _ (Files/createDirectory (.toPath directory) (make-array FileAttribute 0))
        raw (io/file directory "raw") _ (.mkdirs raw)
        source (slurp source-path) skill-text (slurp skill-path)
        skill (edn/read-string skill-text)
        rendered (str (:summary skill) "\n" (pr-str (select-keys skill [:operations :pitfalls])))
        _ (spit (io/file directory "workflow.clj") source)
        _ (save! (io/file directory "inputs.edn") input)
        _ (spit (io/file raw "skill.edn") skill-text)
        _ (spit (io/file raw "skill-context.txt") rendered)
        before (source! target raw "target-before")
        library (source! library-root raw "library-before")
        candidate (fingerprints target)
        manifest {:format :clajent.attempt/v1 :id id :issue issue :pull-request pull-request
                  :phase :running :started-at (str (Instant/now))
                  :target before :library library :previous-attempts previous-attempts
                  :intent {:goal (str "PR #" pull-request " " (name phase)) :workflow-path "workflow.clj"
                           :workflow-sha256 (sha source) :inputs-path "inputs.edn"
                           :inputs-sha256 (sha (slurp (io/file directory "inputs.edn")))}
                  :skills [{:id (:id skill) :version (:version skill)
                            :sha256 (sha skill-text) :content-ref "raw/skill.edn"
                            :rendered-sha256 (sha rendered) :rendered-ref "raw/skill-context.txt"}]
                  :outcome {:host :running :provider :not-invoked
                            :acceptance :pending :integration :not-integrated}
                  :bootstrap-gaps [:host-file-and-command-operations :manual-skill-rendering]
                  :artifacts {:raw "raw/"} :lessons ["lessons.md"]}
        _ (save! (io/file directory "attempt.edn") manifest)
        root (run/run!
              {:name id :input {:phase phase :base base}
               :journal-dir (.getAbsolutePath (io/file raw "events"))}
              (fn [ctx]
                (case phase
                  :reconcile
                  (task/run! ctx {:key :merge-current-main}
                    (fn [_]
                      (assert (= base (git/resolve-commit target "origin/main")))
                      (try
                        {:state :merged-uncommitted
                         :stdout (git/git target "merge" "--no-ff" "--no-commit" base)}
                        (catch clojure.lang.ExceptionInfo error
                          (save! (io/file raw "merge-error.edn") (ex-data error))
                          (let [unmerged (git/git target "diff" "--name-only" "--diff-filter=U")]
                            (if (and (= :command-failed (:kind (ex-data error))) (seq unmerged))
                              {:state :needs-resolution :unmerged (str/split-lines unmerged)}
                              (throw error)))))))
                  :verify
                  (let [checks
                        (task/map! ctx {:concurrency 1}
                          (fn [child {:keys [key argv expect-runtime command-id]}]
                            (task/run! child {:key key}
                              (fn [_]
                                (let [started-at (str (Instant/now))
                                      start (System/nanoTime)
                                      result (apply shell/sh (concat argv [:dir target]))
                                      reported (when expect-runtime
                                                 (try (edn/read-string (first (str/split-lines (:out result))))
                                                      (catch Exception _ nil)))
                                      receipt {:key key :argv argv :exit (:exit result)
                                               :started-at started-at :finished-at (str (Instant/now))
                                               :duration-ms (quot (- (System/nanoTime) start) 1000000)
                                               :reported-runtime reported
                                               :passed? (and (zero? (:exit result))
                                                             (or (nil? expect-runtime)
                                                                 (and (= expect-runtime (:test-runtime reported))
                                                                      (= command-id (:command-id reported)))))}]
                                  (spit (io/file raw (str (name key) ".stdout")) (:out result))
                                  (spit (io/file raw (str (name key) ".stderr")) (:err result))
                                  (save! (io/file directory (str (name key) ".edn")) receipt)
                                  receipt))))
                          (or commands
                              [{:key :bb-suite :argv ["bb" "test"]}
                               {:key :jvm-suite :argv ["clojure" "-Srepro" "-M:test"]}]))
                        remote (task/run! ctx {:key :github-state}
                                 (fn [_]
                                   (if-not pull-request
                                     {:state :not-requested :reason :no-pr-created}
                                     (let [options {:cwd target :repo "joshrotenberg/clajent"}
                                         pr (gh/pr-view pull-request (assoc options :fields
                                              [:number :state :isDraft :headRefOid :baseRefName
                                               :reviewDecision :mergeable :mergeStateStatus]))
                                         checks (gh/pr-checks pull-request options)
                                         runs (gh/api (str "repos/joshrotenberg/clajent/commits/"
                                                           (get pr "headRefOid") "/check-runs")
                                                      (assoc options :method "GET"))]
                                     (save! (io/file raw "github.edn") {:pr pr :checks checks :check-runs runs})
                                     {:pr pr :checks checks
                                      :check-runs (get runs "check_runs")}))))
                        facts {:tracked-apps-absent? (empty? (git/git target "ls-files" "apps"))
                               :base-still-current? (= base (git/resolve-commit target "origin/main"))
                               :unmerged-absent? (empty? (git/git target "diff" "--name-only" "--diff-filter=U"))
                               :candidate-unchanged? (= candidate (fingerprints target))}]
                    (save! (io/file directory "github-checks.edn") remote)
                    (when-not (and (every? :passed? checks) (every? true? (vals facts)))
                      (throw (ex-info "Candidate verification failed" {:checks checks :facts facts})))
                    {:state :checks-passed :candidate-files candidate :checks checks :facts facts
                     :remote remote}))))
        _ (save! (io/file raw "root.edn") root)
        after (source! target raw "target-after")
        store (history/store {:root (.getAbsolutePath (io/file raw "history"))})
        record (history/run-record root) _ (history/publish! store record)
        _ (assert (= record (history/read-record store (:id record))))
        receipt {:host (:status root) :value (:value root) :error (:error root) :target-after after}
        final (assoc manifest :phase :settled :finished-at (str (Instant/now))
                     :outcome {:host (:status root) :provider :not-invoked
                               :verification (if (= :completed (:status root))
                                               (get-in root [:value :state]) :checks-failed)
                               :acceptance :pending
                               :integration :not-integrated}
                     :history {:id (:id record) :round-trip? true} :checks [receipt])]
    (save! (io/file directory "checks.edn") receipt)
    (save! (io/file directory "attempt.edn") final)
    (prn (select-keys final [:id :outcome :history]))
    (assert (= :completed (:status root)) "Failed attempt retained; inspect before any follow-up")))
