(ns project.checks
  "Repository checks specific to clajent that return data: retired names and
  plugin validation. The generic checks are in clajent.checks. Each takes the
  absolute repository root and only reads."
  (:require [clajent.checks :as checks]
            [clojure.string :as str]))

(def retired
  "Extended regular expressions for names removed from clajent that should not
  reappear. POSIX ERE has no \\b, so word edges are spelled out."
  ["(^|[^A-Za-z0-9_])guidance/" "(^|[^A-Za-z0-9_])clajent\\.skills([^A-Za-z0-9_]|$)"])

(defn stale-references
  "git grep -E for each pattern over tracked files, excluding .cj/src/project/
  where the patterns are defined. Returns {:ok? :patterns :matches [line]}."
  ([root] (stale-references root retired))
  ([root patterns]
   (let [r (checks/command root (into ["git" "grep" "-n" "-I" "-E"]
                                      (concat (mapcat #(vector "-e" %) patterns)
                                              ["--" "." ":(exclude).cj/src/project/"]))
                           {:tail 20000})]
     (when-not (#{0 1} (:exit r))
       (throw (ex-info "git grep failed" {:kind :command-failed :result r})))
     (let [matches (vec (remove str/blank? (str/split-lines (:out r))))]
       {:ok? (empty? matches) :patterns patterns :matches matches}))))

(defn plugin-validate
  "claude plugin validate cj/plugin/cj --strict with the claude binary at path, or a
  skipped result when path is nil. Returns clajent.checks/command's map, or
  {:ok? true :skipped? true :reason}."
  [root claude]
  (if claude
    (checks/command root [claude "plugin" "validate" "cj/plugin/cj" "--strict"])
    (checks/skipped "claude is not on PATH")))
