(ns clajent.checks
  "Helpers for a project's check recipe. Each check takes the absolute
  repository root, only reads, and returns a map with :ok?. run-steps runs
  checks in order and reports which failed and which were skipped."
  (:require [clajent.proc :as proc]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def clojure-test-failures
  "The FAIL and ERROR lines in clojure.test output."
  #"(?m)^(?:FAIL|ERROR) in \(.*$")

(def cargo-failures
  "Lines that name what failed in cargo, clippy, rustdoc and rustfmt output:
  failing tests and doc tests, panics, errors (including warnings denied with
  -D warnings) and rustfmt diffs. Warnings themselves do not match."
  #"(?m)^(?:test .* \.\.\. FAILED|thread '.*' panicked at .*|error(?:\[\w+\])?: .*|Diff in .*)$")

(defn- keep-tail [s n]
  (let [s (or s "")] (subs s (max 0 (- (count s) n)))))

(defn command
  "Run argv in cwd and return {:argv :exit :ok? :out :err :truncated?}. :ok? is
  true when the command exited 0. :out and :err keep the last :tail characters
  (default 4000) of what was captured. Capture keeps the first 16 MiB of each
  stream; :truncated? is true when either stream exceeded it, in which case the
  tail is not the end of the real output. :failures is a regex such as
  clojure-test-failures or cargo-failures; the result's :failures, present when
  the command did not pass and there are any, holds every distinct match from
  the whole capture of both streams, so what failed is named even when the tail
  does not reach it. :env overlays the environment."
  ([cwd argv] (command cwd argv {}))
  ([cwd argv {:keys [env tail failures] :or {env {} tail 4000}}]
   (let [r (proc/run! {:argv argv :cwd cwd :env env
                       :stdout-limit-bytes 16777216 :stderr-limit-bytes 16777216})
         ok? (= :completed (:status r))
         out (get-in r [:stdout :text])
         err (get-in r [:stderr :text])
         found (when (and failures (not ok?))
                 (vec (distinct (map #(if (vector? %) (first %) %)
                                     (re-seq failures (str out "\n" err))))))]
     (cond-> {:argv argv
              :exit (get-in r [:process :exit-code])
              :ok? ok?
              :out (keep-tail out tail)
              :err (keep-tail (str err (some-> (:execution-error r) str)) tail)
              :truncated? (boolean (or (get-in r [:stdout :truncated?]) (get-in r [:stderr :truncated?])))}
       (seq found) (assoc :failures found)))))

(defn repo-root
  "The top level of the Git work tree containing cwd."
  [cwd]
  (let [r (command cwd ["git" "rev-parse" "--show-toplevel"])]
    (when-not (:ok? r)
      (throw (ex-info "Not inside a Git work tree" {:kind :not-a-repo :cwd cwd})))
    (str/trim (:out r))))

(defn- tracked [root pathspecs]
  (let [r (proc/run! {:argv (into ["git" "ls-files" "-z" "--"] pathspecs) :cwd root})]
    (when-not (and (= :completed (:status r)) (zero? (get-in r [:process :exit-code] -1)))
      (throw (ex-info "git ls-files failed" {:kind :command-failed :root root :result (select-keys r [:status :process])})))
    (vec (remove str/blank? (str/split (or (get-in r [:stdout :text]) "") #"\u0000")))))

(defn skipped
  "A passing result for a step that did not run, listed in run-steps' :skipped."
  [reason]
  {:ok? true :skipped? true :reason reason})

(defn- strip-code
  "Markdown text without fenced code blocks (``` or ~~~) and inline code spans
  (one or two backticks)."
  [text]
  (-> text
      (str/replace #"(?ms)^\s*```.*?^\s*```[^\n]*$" "")
      (str/replace #"(?ms)^\s*~~~.*?^\s*~~~[^\n]*$" "")
      (str/replace #"``[^\n]*?``" "")
      (str/replace #"`[^`\n]*`" "")))

(defn- local-target [target]
  (when-not (or (str/starts-with? target "#") (re-find #"^[A-Za-z][A-Za-z0-9+.-]*:" target))
    (let [path (first (str/split target #"[#?]" 2))]
      (when-not (str/blank? path)
        (try (java.net.URLDecoder/decode (str/replace path "+" "%2B") "UTF-8")
             (catch IllegalArgumentException _ path))))))

(defn broken-links
  "Relative links in tracked Markdown files whose target does not exist.
  Returns {:ok? :checked :broken [{:file :link}]}. URLs and in-page anchors are
  skipped; links inside code are ignored. A link starting with / is relative to
  root. A tracked file deleted from the work tree is skipped."
  [root]
  (let [files (vec (filter #(.isFile (io/file root %)) (tracked root ["*.md"])))
        broken (vec (for [file files
                          [_ link] (re-seq #"\]\(<?([^)\s>]+)>?(?:\s+\"[^\"]*\")?\)"
                                           (strip-code (slurp (io/file root file))))
                          :let [path (local-target link)]
                          :when (and path
                                     (not (.exists (if (str/starts-with? path "/")
                                                     (io/file root (subs path 1))
                                                     (io/file (.getParentFile (io/file root file)) path)))))]
                      {:file file :link link}))]
    {:ok? (empty? broken) :checked (count files) :broken broken}))

(def ^:private em-dash "U+2014, spelled as an escape so this file does not match." "\u2014")

(def text-files "The pathspecs em-dashes reads by default." ["*.md" "*.clj" "*.edn" "*.json"])

(defn em-dashes
  "Lines with an em dash in tracked files matching :pathspecs (default
  text-files), Git pathspecs such as \"*.md\" or \"docs/\". A tracked file
  deleted from the work tree is skipped. Returns
  {:ok? :checked :matches [{:file :line}]}, :line 1-based."
  ([root] (em-dashes root {}))
  ([root {:keys [pathspecs] :or {pathspecs text-files}}]
   (let [files (vec (filter #(.isFile (io/file root %)) (tracked root pathspecs)))
         matches (vec (for [file files
                            [i line] (map-indexed vector (str/split-lines (slurp (io/file root file))))
                            :when (str/includes? line em-dash)]
                        {:file file :line (inc i)}))]
     {:ok? (empty? matches) :checked (count files) :matches matches})))

(def conventional-subject
  "A conventional-commit subject: type, optional (scope), optional !, colon,
  text. Git's default revert subject (Revert \"...\") also matches."
  #"^(?:(feat|fix|docs|style|refactor|perf|test|build|ci|chore|revert)(\([^)\s]+\))?!?: \S|Revert \")")

(def attribution
  "Commit message lines that attribute the work to someone other than its author
  or to a tool: a Co-Authored-By, Assisted-By or Generated-By trailer, or a line
  that starts with \"Generated with\" after any emoji or punctuation."
  #"(?i)^\s*(?:(?:co-authored-by|assisted-by|generated-by)\s*:|\W*generated with\b)")

(defn- commits
  "Non-merge commits in base..HEAD as [{:commit :subject :body}], oldest first,
  or nil when base does not name a commit."
  [root base]
  (when (:ok? (command root ["git" "rev-parse" "--verify" "--quiet" (str base "^{commit}")]))
    (let [r (command root ["git" "log" "--no-merges" "--reverse" "--format=%H%x00%B%x1e" (str base "..HEAD")]
                     {:tail 16777216})]
      (when-not (:ok? r)
        (throw (ex-info "git log failed" {:kind :command-failed :result r})))
      (when (:truncated? r)
        (throw (ex-info "git log output was cut off; the branch is too long to check whole"
                        {:kind :output-limit :base base})))
      (vec (for [entry (str/split (:out r) #"\u001e")
                 :let [[sha body] (str/split (str/triml entry) #"\u0000" 2)]
                 :when (not (str/blank? sha))]
             {:commit sha :subject (first (str/split-lines (or body ""))) :body (or body "")})))))

(defn commit-messages
  "Commit messages in :base..HEAD (default origin/main), merge commits skipped:
  each subject matches conventional-subject, and no line matches attribution.
  Returns {:ok? :base :checked :problems [{:commit :subject :problem :line}]},
  with :problem :subject or :attribution, or a skipped result when base does
  not name a commit."
  ([root] (commit-messages root {}))
  ([root {:keys [base] :or {base "origin/main"}}]
   (if-let [cs (commits root base)]
     (let [problems (vec (concat
                          (for [{:keys [commit subject]} cs
                                :when (not (re-find conventional-subject subject))]
                            {:commit commit :subject subject :problem :subject})
                          (for [{:keys [commit subject body]} cs
                                line (str/split-lines body)
                                :when (re-find attribution line)]
                            {:commit commit :subject subject :problem :attribution :line line})))]
       {:ok? (empty? problems) :base base :checked (count cs) :problems problems})
     (skipped (str base " does not name a commit")))))

(defn run-steps
  "Run steps in order and return {:ok? :failed :skipped :steps}. steps is an
  ordered map (an array-map) or a sequence of [name f] pairs; a vector keeps
  its order past the 8 entries an array-map holds before assoc turns it into a
  hash map. Each f takes no arguments and returns a map with :ok?. Every step
  runs even when an earlier one fails; a step that throws fails with the
  exception's message under :error and the :kind of its ex-data, when it has
  one, under :kind. :steps maps each name to its result in run order, :failed
  names the steps whose result is not :ok?, and :skipped the steps whose result
  has :skipped? true (see skipped)."
  [steps]
  (let [results (vec (for [[k f] steps]
                       [k (try (f)
                               (catch Throwable e
                                 (cond-> {:ok? false :error (or (ex-message e) (str e))}
                                   (:kind (ex-data e)) (assoc :kind (:kind (ex-data e))))))]))
        failed (vec (for [[k r] results :when (not (:ok? r))] k))]
    {:ok? (empty? failed)
     :failed failed
     :skipped (vec (for [[k r] results :when (:skipped? r)] k))
     :steps (apply array-map (mapcat identity results))}))
