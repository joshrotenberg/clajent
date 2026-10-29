(ns clajent.git
  "Git as plain data, extracted from Babagent. Every function that runs Git takes
  a required cwd first: an absolute existing directory. NUL-delimited machine output
  preserves unusual path names."
  (:refer-clojure :exclude [log])
  (:require [clajent.internal.tools :as tools]
            [clojure.string :as str]))

(defn git
  "Run an explicit Git command in cwd and return stdout. This low-level escape
  hatch can mutate a repository; higher-level readers below only inspect it.
  After a failed mutation, inspect its effects; do not replay it automatically."
  [cwd & args]
  (:out (tools/run "git" (into ["--no-pager" "-c" "core.quotepath=false"] args) {:cwd cwd})))

(defn- read-git [cwd & args]
  (apply git cwd "--no-optional-locks" args))

(def ^:private codes
  {\. :unmodified \M :modified \T :type-changed \A :added \D :deleted
   \R :renamed \C :copied \U :unmerged})

(defn- malformed! [operation]
  (throw (ex-info "Malformed Git machine output" {:kind :invalid-command-output :operation operation})))

(defn- records [text]
  (when-not (string? text) (tools/invalid! "Expected Git output text" {}))
  (if (empty? text) []
      (do (when-not (str/ends-with? text "\u0000") (malformed! :framing))
          (vec (butlast (str/split text #"\u0000" -1))))))

(defn- change [fields path-index]
  (when-not (and (= (inc path-index) (count fields))
                 (= 2 (count (second fields)))
                 (every? codes (second fields)))
    (malformed! :status))
  {:path (nth fields path-index)
   :staged (codes (nth (second fields) 0))
   :unstaged (codes (nth (second fields) 1))})

(defn parse-status
  "Parse `git status --porcelain=v2 --branch -z`. Paths are literal strings,
  including spaces, tabs, newlines and UTF-8 Unicode; renames include :from.
  Byte paths that are not UTF-8 cannot round-trip through this text API."
  [text]
  (loop [entries (seq (records text)) result {:branch {} :changes [] :untracked []}]
    (if-let [entry (first entries)]
      (cond
        (str/starts-with? entry "# ")
        (let [[_ key value] (re-matches #"# branch\.([^ ]+) (.*)" entry)
              result (case key
                       "oid" (assoc-in result [:branch :oid] value)
                       "head" (assoc-in result [:branch :head] value)
                       "upstream" (assoc-in result [:branch :upstream] value)
                       "ab" (let [[_ ahead behind] (re-matches #"\+(\d+) -(\d+)" value)]
                              (when-not ahead (malformed! :status))
                              (-> result (assoc-in [:branch :ahead] (parse-long ahead))
                                  (assoc-in [:branch :behind] (parse-long behind))))
                       result)]
          (recur (next entries) result))

        (str/starts-with? entry "1 ")
        (recur (next entries) (update result :changes conj (change (str/split entry #" " 9) 8)))

        (str/starts-with? entry "2 ")
        (do (when-not (second entries) (malformed! :status))
            (recur (nnext entries)
                   (update result :changes conj
                           (assoc (change (str/split entry #" " 10) 9) :from (second entries)))))

        (str/starts-with? entry "u ")
        (let [fields (str/split entry #" " 11)]
          (when-not (= 11 (count fields)) (malformed! :status))
          (recur (next entries)
                 (update result :changes conj {:path (nth fields 10)
                                               :staged :unmerged :unstaged :unmerged})))

        (str/starts-with? entry "? ")
        (recur (next entries) (update result :untracked conj (subs entry 2)))

        (str/starts-with? entry "! ") (recur (next entries) result)
        :else (malformed! :status))
      result)))

(defn status
  "Return branch, ahead/behind, changes and untracked paths without optional
  index refresh writes. Rename detection and normal untracked listing override
  display configuration; native Git environment/repository selection is retained."
  [cwd] (parse-status (read-git cwd "status" "--porcelain=v2" "--branch" "-z"
                              "--renames" "--untracked-files=normal")))

(defn log
  "Return the last :n commits (default 10, maximum 10000) as an eager vector."
  ([cwd] (log cwd {}))
  ([cwd options]
   (tools/options! options #{:n})
   (let [n (get options :n 10)]
     (tools/integer! n 1 10000 :n)
     (let [fields (records (read-git cwd "log" (str "--max-count=" n) "--no-show-signature" "--no-notes"
                                "--encoding=UTF-8"
                                "--format=%H%x00%h%x00%an%x00%ae%x00%aI%x00%s" "-z"))]
       (when-not (zero? (mod (count fields) 6)) (malformed! :log))
       (mapv #(zipmap [:sha :short :author :email :date :subject] %) (partition 6 fields))))))

(defn resolve-commit
  "Resolve an explicit revision once to a full commit ID, including revisions
  such as HEAD~1. rev-parse's end-of-options keeps refs separate from flags."
  [cwd revision]
  (tools/text! revision :revision)
  (str/trim (read-git cwd "rev-parse" "--verify" "--end-of-options" (str revision "^{commit}"))))

(defn parse-diff-stat
  "Parse `git diff --numstat -z`. Binary line counts are nil. Renames retain
  the new :path and old :from without Git's display quoting. Paths must be UTF-8."
  [text]
  (loop [entries (seq (records text)) result []]
    (if-let [entry (first entries)]
      (let [[added deleted path :as fields] (str/split entry #"\t" 3)
            count-lines (fn [s] (if (= "-" s) nil
                                    (if (and s (re-matches #"\d+" s)) (parse-long s)
                                        (malformed! :diff-stat))))]
        (when-not (= 3 (count fields)) (malformed! :diff-stat))
        (let [record {:added (count-lines added) :deleted (count-lines deleted) :path path}]
          (if (empty? path)
            (do (when-not (and (second entries) (nth entries 2 nil)) (malformed! :diff-stat))
                (recur (nthnext entries 3)
                       (conj result (assoc record :from (second entries) :path (nth entries 2)))))
            (recur (next entries) (conj result record)))))
      result)))

(defn diff-stat
  "Return root-relative working-tree line counts against the index, or against
  an explicit resolved commit. Enable rename detection; exclude untracked files."
  ([cwd] (diff-stat cwd nil))
  ([cwd revision]
   (parse-diff-stat
    (apply read-git cwd (cond-> ["diff" "--no-ext-diff" "--no-textconv" "--no-relative"
                               "--find-renames" "--numstat" "-z"]
                    (some? revision) (conj (resolve-commit cwd revision))
                    true (conj "--"))))))
