(ns clajent.toolbox
  "Small review workbench functions and EDN artifact tasks. No registry, hidden
  sessions, or background process survives an ordinary bb task invocation."
  (:require [clajent.core :as core]
            [clajent.repl :as demo]
            [clajent.work :as work]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.pprint :as pprint]
            [clojure.string :as str]))

(def ^:private max-diff-chars 64000)

(defn- invalid! [message data]
  (throw (ex-info message (assoc data :kind :invalid-toolbox-input))))

(defn- nonblank! [value name]
  (when-not (and (string? value) (not (str/blank? value))
                 (not (str/includes? value "\u0000")))
    (invalid! "Expected a nonblank string without NUL characters" {:argument name})))

(defn- git [repo & args]
  (let [{:keys [exit out err]}
        (apply shell/sh (concat ["git" "--no-pager" "-c" "core.quotepath=false"
                                "-c" "color.ui=false" "-c" "diff.suppressBlankEmpty=false"
                                "-c" "i18n.logOutputEncoding=UTF-8"]
                               args [:dir repo :encoding "UTF-8"]))]
    (when-not (zero? exit)
      (throw (ex-info "Read-only Git context command failed"
                      {:kind :context-command-failed :argv (vec args)
                       :exit exit :stderr err})))
    out))

(defn- resolve-commit [repo revision]
  (str/trim (git repo "rev-parse" "--verify" "--end-of-options"
                 (str revision "^{commit}"))))

(defn review-context
  "Resolve explicit base/revision refs once, then collect only those commits.
  Dirty working files are excluded. This runs read-only Git commands and returns
  deterministic EDN data for the same commits/focus. Diffs over 64,000 characters
  are rejected to keep this example bounded; no truncation is hidden."
  [repo base revision focus]
  (doseq [[name value] [[:repo repo] [:base base] [:revision revision] [:focus focus]]]
    (nonblank! value name))
  (let [directory (io/file repo)]
    (when-not (and (.isAbsolute directory) (.isDirectory directory))
      (invalid! "Repository must be an explicit absolute existing directory" {:argument :repo}))
    (let [repo (.getCanonicalPath directory)
          base-id (resolve-commit repo base)
          revision-id (resolve-commit repo revision)
          diff (git repo "diff" "--no-ext-diff" "--no-textconv" "--no-color"
                    "--no-renames" "--no-relative" "--diff-algorithm=myers"
                    "--no-indent-heuristic" "--unified=3" "--inter-hunk-context=0"
                    "--full-index" "--submodule=short" "--ignore-submodules=none" "-O/dev/null"
                    "--src-prefix=a/" "--dst-prefix=b/"
                    base-id revision-id "--")
          changed (git repo "diff" "--no-ext-diff" "--no-textconv" "--no-renames"
                       "--name-status" "-z" base-id revision-id "--")
          changed-files (mapv (fn [[status path]] {:status status :path path})
                              (partition 2 (str/split changed #"\u0000")))
          commit-fact (fn [id]
                        {:id id :subject (str/trim (git repo "show" "--no-patch"
                                                       "--format=%s" id "--"))})]
      (when (> (count diff) max-diff-chars)
        (invalid! "Diff exceeds the bounded example's 64,000 character limit"
                  {:argument :diff :characters (count diff) :limit max-diff-chars}))
      {:format :clajent/review-context-v1
       :source {:kind :git :repo repo :base base-id :revision revision-id}
       :input {:revision revision-id :diff diff :focus focus}
       :facts {:base (commit-fact base-id) :revision (commit-fact revision-id)
               :changed-files changed-files}})))

(defn fixed-context
  "The original bounded diff example, explicitly labeled as synthetic input."
  []
  {:format :clajent/review-context-v1
   :source {:kind :synthetic :revision (:revision demo/fixed-input)}
   :input demo/fixed-input
   :facts {:note "Invented diff input; no repository was inspected."}})

(defn- context! [context]
  (when-not (and (map? context) (= :clajent/review-context-v1 (:format context)))
    (invalid! "Expected a review-context-v1 EDN artifact" {:argument :context}))
  context)

(defn prepare
  "Capture the existing review definition/input and build both providers' plans.
  cwd is explicit and used by both providers. No provider launches here. The
  returned in-memory value contains :spec functions; use plans-artifact to save
  only EDN data. Host options remain separate when starting a real invocation."
  [context cwd]
  (context! context)
  (let [base-spec demo/review-work
        render (:prompt base-spec)
        spec (assoc base-spec :prompt
                    (fn [input]
                      (str (render input) "\n\nPinned context facts (EDN):\n"
                           (pr-str (:facts context)))))
        input (:input context)
        settings (:settings (demo/prepare-experiment cwd))
        requests (update-vals settings #(work/prepare spec input %))]
    {:context context :spec spec :input input :settings settings :requests requests
     :plans (update-vals requests core/plan)}))

(defn plans-artifact [experiment]
  {:format :clajent/review-plans-v1
   :context (:context experiment)
   :requests (:requests experiment)
   :plans (:plans experiment)})

(defn- terminal-results! [results]
  (when-not (and (= #{:claude :codex} (set (keys results)))
                 (every? #(and (map? %) (contains? #{:completed :failed :cancelled :timed-out}
                                                  (:status %)))
                         (vals results)))
    (invalid! "Collect terminal results for both providers before saving or checking"
              {:argument :results}))
  results)

(defn results-artifact
  "Save terminal data only. Handles, functions, waiting sentinels, and callbacks
  are not a durable run format. Collect again if a handle is still running."
  [experiment]
  (let [results (terminal-results! (:results experiment))]
    {:format :clajent/review-results-v1
     :context (:context experiment)
     :requests (:requests experiment)
     :results results}))

(defn findings
  "Compute separate local reports from saved terminal results. This verifies
  shape and revision correspondence, not review quality or an agent's claims."
  [artifact]
  (when-not (= :clajent/review-results-v1 (:format artifact))
    (invalid! "Expected a review-results-v1 EDN artifact" {:argument :results}))
  (context! (:context artifact))
  (let [spec demo/review-work
        input (get-in artifact [:context :input])
        results (terminal-results! (:results artifact))
        reports (update-vals results #(work/check spec input %))]
    {:format :clajent/review-findings-v1
     :work-id (:id spec)
     :revision (:revision input)
     :checked :shape-and-revision-correspondence
     :review-quality :not-verified
     :reports reports
     :executions (update-vals results #(select-keys % [:status :session :error]))
     :findings (into {} (keep (fn [[provider result]]
                               (when (= :accepted (get-in reports [provider :status]))
                                 [provider (get (:data result) "findings")]))
                             results))}))

(defn read-edn
  "Read exactly one EDN value without evaluating forms or custom tagged readers."
  [path]
  (with-open [reader (java.io.PushbackReader. (io/reader path))]
    (let [eof (Object.)
          options {:eof eof :readers {}
                   :default (fn [tag _] (invalid! "Custom EDN tags are not supported" {:tag tag}))}
          [value trailing] (binding [*data-readers* {}]
                             [(edn/read options reader) (edn/read options reader)])]
      (when (or (identical? eof value) (not (identical? eof trailing)))
        (invalid! "Artifact must contain exactly one EDN value" {:path (str path)}))
      value)))

(defn write-edn!
  "Write a caller-selected EDN artifact path, creating its parent directories.
  An existing file at that explicit path is replaced. Returns its absolute path."
  [path value]
  (let [file (.getAbsoluteFile (io/file path))]
    (io/make-parents file)
    (with-open [writer (io/writer file)]
      (binding [*out* writer *print-length* nil *print-level* nil]
        (pprint/pprint value)))
    (.getPath file)))

(defn collect-artifact! [results-path findings-path]
  (write-edn! findings-path (findings (read-edn results-path))))

(defn fixture!
  "Exercise both common CLI adapters using the existing synthetic Python double.
  No Claude or Codex executable is launched. Run from the Clajent repository.
  Keeps explicit context/plans/results/findings EDN files for later bb tasks."
  [artifact-dir]
  (let [root (.getAbsoluteFile (io/file artifact-dir))
        _ (.mkdirs root)
        binary (.getCanonicalPath (io/file "test/fixtures/provider.py"))
        _ (when-not (.isFile (io/file binary))
            (invalid! "Run fixture from the Clajent repository containing test/fixtures/provider.py"
                      {:argument :fixture-binary}))
        context (fixed-context)
        initial (prepare context (.getPath root))
        settings (into {}
                       (mapv (fn [[provider options]]
                               (let [cwd (io/file root (name provider))]
                                 (.mkdirs cwd)
                                 (spit (io/file cwd "fixture.json")
                                       (json/write-str
                                        {"session" (if (= provider :codex)
                                                     "ab482cab-46e9-48fa-a551-870caee2abda"
                                                     "synthetic-toolbox-claude")
                                         "text" "Synthetic terminal answer, not a model review."
                                         "data" {"revision" (get-in context [:input :revision])
                                                 "findings" ["Synthetic fixture finding; no model reviewed this diff."]}}))
                                 [provider (assoc options :cwd (.getPath cwd) :timeout-ms 10000)]))
                             (:settings initial)))
        requests (update-vals settings #(work/prepare (:spec initial) (:input initial) %))
        host {:binary binary}
        experiment (assoc initial :settings settings :requests requests
                          :plans (update-vals requests #(core/plan % host)))
        started (assoc experiment :runs
                       (into {} (mapv (fn [[provider request]] [provider (core/start! request host)])
                                      requests)))
        collected (demo/collect started 15000)
        result-data (results-artifact collected)
        artifacts {:context context :plans (plans-artifact experiment)
                   :results result-data :findings (findings result-data)}]
    (into {} (map (fn [[kind data]]
                    [kind (write-edn! (io/file root (str (name kind) ".edn")) data)])
                  artifacts))))

(defn task!
  "Entry point for small bb.edn tasks. Positional args keep the example visible."
  [task args]
  (let [expected ({"context" 5 "plans" 3 "fixture" 1 "collect" 2} task)]
    (when-not (and expected (= expected (count args)))
      (invalid! "Wrong task or argument count; see docs/TOOLBOX.md"
                {:task task :expected expected :actual (count args)}))
    (let [result (case task
                   "context" (let [[repo base revision focus output] args]
                               (write-edn! output (review-context repo base revision focus)))
                   "plans" (let [[context-path cwd output] args]
                             (write-edn! output (plans-artifact (prepare (read-edn context-path) cwd))))
                   "fixture" (fixture! (first args))
                   "collect" (apply collect-artifact! args))]
      (pprint/pprint result)
      result)))
