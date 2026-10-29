(ns project.checks
  "Repository checks for clajent that return data. Each takes the absolute
  repository root and only reads."
  (:require [clajent.proc :as proc]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defn command
  "Run argv in cwd and return {:argv :exit :ok? :out :err :truncated?}. :out and
  :err keep the last tail characters of what was captured. Capture keeps the
  first 16 MiB of each stream; :truncated? is true when either stream exceeded it,
  in which case the tail is not the end of the real output. :failures, present
  when there are any, holds every clojure.test \"FAIL in (...)\" and
  \"ERROR in (...)\" line from the whole capture, so failing tests are named even
  when the tail does not reach them. :env overlays the environment."
  ([cwd argv] (command cwd argv {}))
  ([cwd argv {:keys [env tail] :or {env {} tail 4000}}]
   (let [r (proc/run! {:argv argv :cwd cwd :env env
                       :stdout-limit-bytes 16777216 :stderr-limit-bytes 16777216})
         keep-tail #(let [s (or % "")] (subs s (max 0 (- (count s) tail))))
         failures (vec (re-seq #"(?m)^(?:FAIL|ERROR) in \(.*$"
                               (str (get-in r [:stdout :text]) "\n" (get-in r [:stderr :text]))))]
     (cond-> {:argv argv
              :exit (get-in r [:process :exit-code])
              :ok? (= :completed (:status r))
              :out (keep-tail (get-in r [:stdout :text]))
              :err (keep-tail (str (get-in r [:stderr :text]) (some-> (:execution-error r) str)))
              :truncated? (boolean (or (get-in r [:stdout :truncated?]) (get-in r [:stderr :truncated?])))}
       (seq failures) (assoc :failures failures)))))

(defn repo-root
  "The top level of the Git work tree containing cwd."
  [cwd]
  (let [r (command cwd ["git" "rev-parse" "--show-toplevel"])]
    (when-not (:ok? r)
      (throw (ex-info "Not inside a Git work tree" {:kind :not-a-repo :cwd cwd})))
    (str/trim (:out r))))

(defn- tracked [root pathspec]
  (let [r (proc/run! {:argv ["git" "ls-files" "-z" "--" pathspec] :cwd root})]
    (when-not (and (= :completed (:status r)) (zero? (get-in r [:process :exit-code] -1)))
      (throw (ex-info "git ls-files failed" {:kind :command-failed :root root :result (select-keys r [:status :process])})))
    (vec (remove str/blank? (str/split (or (get-in r [:stdout :text]) "") #"\u0000")))))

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
  skipped; links inside code are ignored."
  [root]
  (let [files (tracked root "*.md")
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

(def retired
  "Extended regular expressions for names removed from clajent that should not
  reappear. POSIX ERE has no \\b, so word edges are spelled out."
  ["(^|[^A-Za-z0-9_])guidance/" "(^|[^A-Za-z0-9_])clajent\\.skills([^A-Za-z0-9_]|$)"])

(defn stale-references
  "git grep -E for each pattern over tracked files, excluding .cj/src/project/
  where the patterns are defined. Returns {:ok? :patterns :matches [line]}."
  ([root] (stale-references root retired))
  ([root patterns]
   (let [r (command root (into ["git" "grep" "-n" "-I" "-E"]
                               (concat (mapcat #(vector "-e" %) patterns)
                                       ["--" "." ":(exclude).cj/src/project/"]))
                    {:tail 20000})]
     (when-not (#{0 1} (:exit r))
       (throw (ex-info "git grep failed" {:kind :command-failed :result r})))
     (let [matches (vec (remove str/blank? (str/split-lines (:out r))))]
       {:ok? (empty? matches) :patterns patterns :matches matches}))))

(def em-dash "U+2014, spelled as an escape so this file does not match." "\u2014")

(def text-files "Pathspecs the em dash check reads." ["*.md" "*.clj" "*.edn" "*.json"])

(defn em-dashes
  "Lines with an em dash in tracked Markdown, Clojure, EDN and JSON files. A
  tracked file deleted from the work tree is skipped. Returns {:ok? :checked :matches [{:file :line}]}, :line 1-based."
  [root]
  (let [files (vec (filter #(.isFile (io/file root %)) (distinct (mapcat #(tracked root %) text-files))))
        matches (vec (for [file files
                           [i line] (map-indexed vector (str/split-lines (slurp (io/file root file))))
                           :when (str/includes? line em-dash)]
                       {:file file :line (inc i)}))]
    {:ok? (empty? matches) :checked (count files) :matches matches}))

(def conventional-subject
  "A conventional-commit subject: type, optional (scope), optional !, colon, text."
  #"^(?:(feat|fix|docs|style|refactor|perf|test|build|ci|chore|revert)(\([^)\s]+\))?!?: \S|Revert \")")

(def attribution
  "Commit message lines that attribute the work to someone other than its author
  or to a tool."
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
  "Commit messages in base..HEAD (default origin/main): each subject has a
  conventional-commit prefix, and no line is an attribution trailer
  (Co-Authored-By and the like) or says \"Generated with\". Returns
  {:ok? :base :checked :problems [{:commit :subject :problem :line}]}, with
  :problem :subject or :attribution, or a skipped result when base does not
  exist."
  ([root] (commit-messages root "origin/main"))
  ([root base]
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
     {:ok? true :skipped? true :reason (str base " does not name a commit")})))

(defn plugin-validate
  "claude plugin validate plugin/cj --strict with the claude binary at path, or a
  skipped result when path is nil. Returns command's map, or
  {:ok? true :skipped? true :reason}."
  [root claude]
  (if claude
    (command root [claude "plugin" "validate" "plugin/cj" "--strict"])
    {:ok? true :skipped? true :reason "claude is not on PATH"}))
