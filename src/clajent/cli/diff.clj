(ns clajent.cli.diff
  "A PR diff prepared for a review prompt, as review-pr and address-review use
  it: refuse an empty diff, replace each fully deleted file with one summary
  line, and truncate."
  (:require [clojure.string :as str]))

(def max-diff "Characters of diff kept in a prompt." 200000)

(defn check-diff!
  "Throw :empty-diff when the PR's diff is blank."
  [pr diff]
  (when (str/blank? diff)
    (throw (ex-info (str "PR " pr " has an empty diff; if it was just pushed, wait and re-run")
                    {:kind :empty-diff :pr pr}))))

(defn- old-path
  "The a/ path from a --- line or the diff --git line. Git appends a tab to paths
  with spaces and quotes paths with special characters (keeping C escapes); the tab
  and quotes are removed, escapes are kept."
  [header]
  (let [unquote #(if (and (str/starts-with? % "\"") (str/ends-with? % "\"")) (subs % 1 (dec (count %))) %)
        strip-a #(str/replace-first % #"^a/" "")]
    (or (some #(when (str/starts-with? % "--- ") (-> (subs % 4) (str/replace #"\t$" "") unquote strip-a)) header)
        (let [line (first header)]
          (or (some-> (re-find #"^diff --git (\"a/(?:[^\"\\]|\\.)*\") " line) second unquote strip-a)
              (second (re-find #"^diff --git a/(.+) b/\1$" line))
              (subs line (count "diff --git ")))))))

(defn- deleted-file-summary
  "One line for a file section deleted in full, or nil for any other section."
  [section]
  (let [lines (str/split-lines section)
        [header body] (split-with #(not (str/starts-with? % "+++ ")) lines)]
    (when (some #(str/starts-with? % "deleted file mode") header)
      (let [size (if (some #(str/starts-with? % "Binary files ") header)
                   "binary"
                   (str (count (filter #(str/starts-with? % "-") (rest body))) " lines"))]
        (str "deleted: " (old-path header) " (" size ")\n")))))

(defn prepare-diff
  "Replace each fully deleted file with one summary line, then truncate at
  max-diff. :chars is the length after summarizing and before truncation."
  [diff]
  (let [sections (str/split diff #"(?m)^(?=diff --git )")
        summaries (map deleted-file-summary sections)
        text (apply str (map #(or %2 %1) sections summaries))]
    {:text (subs text 0 (min (count text) max-diff))
     :chars (count text)
     :deleted-files (count (remove nil? summaries))
     :truncated? (> (count text) max-diff)}))
