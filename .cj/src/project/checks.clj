(ns project.checks
  "Repository checks for clajent that return data. Each takes the absolute
  repository root and only reads."
  (:require [clajent.proc :as proc]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defn command
  "Run argv in cwd and return {:argv :exit :ok? :out :err}. :out and :err keep
  their last tail characters; :env overlays the environment."
  ([cwd argv] (command cwd argv {}))
  ([cwd argv {:keys [env tail] :or {env {} tail 4000}}]
   (let [r (proc/run! {:argv argv :cwd cwd :env env
                       :stdout-limit-bytes 16777216 :stderr-limit-bytes 16777216})
         keep-tail #(let [s (or % "")] (subs s (max 0 (- (count s) tail))))]
     {:argv argv
      :exit (get-in r [:process :exit-code])
      :ok? (= :completed (:status r))
      :out (keep-tail (get-in r [:stdout :text]))
      :err (keep-tail (str (get-in r [:stderr :text]) (some-> (:execution-error r) str)))})))

(defn repo-root
  "The top level of the Git work tree containing cwd."
  [cwd]
  (let [r (command cwd ["git" "rev-parse" "--show-toplevel"])]
    (when-not (:ok? r)
      (throw (ex-info "Not inside a Git work tree" {:kind :not-a-repo :cwd cwd})))
    (str/trim (:out r))))

(defn- tracked [root pathspec]
  (let [r (proc/run! {:argv ["git" "ls-files" "-z" "--" pathspec] :cwd root})]
    (vec (remove str/blank? (str/split (get-in r [:stdout :text]) #"\u0000")))))

(defn- strip-code
  "Markdown text without fenced code blocks and inline code spans."
  [text]
  (-> text
      (str/replace #"(?ms)^\s*```.*?^\s*```[^\n]*$" "")
      (str/replace #"`[^`\n]*`" "")))

(defn- local-target [target]
  (when-not (or (str/starts-with? target "#") (re-find #"^[A-Za-z][A-Za-z0-9+.-]*:" target))
    (let [path (first (str/split target #"[#?]" 2))]
      (when-not (str/blank? path) path))))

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
  "Patterns for names removed from clajent that should not reappear."
  ["\\bguidance/" "\\bclajent\\.skills\\b"])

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
