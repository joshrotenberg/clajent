(ns cj.recipes.work-issue
  "Work one issue on a new branch with one provider turn; return the changes as data."
  (:require [clajent.core :as agent]
            [clajent.gh :as gh]
            [clajent.git :as git]
            [clojure.string :as str]))

(def provider-options
  {:claude {:permission-mode "acceptEdits" :allowed-tools ["Bash"] :max-turns 200}
   :codex {:sandbox "workspace-write" :approval-policy "never"}})

(defn- value! [flag more]
  (or (first more) (throw (ex-info (str flag " needs a value") {:kind :invalid-input}))))

(defn parse-args [args]
  (loop [[a & more :as args] args opts {:provider :claude}]
    (cond
      (empty? args) opts
      (= "--provider" a) (recur (rest more) (assoc opts :provider (keyword (value! a more))))
      (= "--repo" a) (recur (rest more) (assoc opts :repo (value! a more)))
      (= "--branch" a) (recur (rest more) (assoc opts :branch (value! a more)))
      (= "--model" a) (recur (rest more) (assoc opts :model (value! a more)))
      (re-matches #"\d+" a) (recur more (assoc opts :issue (parse-long a)))
      :else (throw (ex-info (str "Unexpected argument: " a) {:kind :invalid-input})))))

(defn slug
  "Lowercase words of title joined by -, keeping whole words up to 40 characters."
  [title]
  (let [words (remove str/blank? (str/split (str/lower-case title) #"[^a-z0-9]+"))
        kept (reduce (fn [acc w]
                       (let [joined (if (empty? acc) w (str acc "-" w))]
                         (if (<= (count joined) 40) joined (reduced acc))))
                     "" words)
        s (if (and (empty? kept) (seq words)) (subs (first words) 0 (min 40 (count (first words)))) kept)]
    (if (str/blank? s) "work" s)))

(defn prompt [issue]
  (str "Resolve this GitHub issue in the current repository. Read the code first, make the "
       "smallest complete change, add or update tests, and run the project's checks. "
       "Do not commit, push, or open a pull request. End with a short summary of what "
       "changed and the result of the checks.\n\n"
       "Issue #" (get issue "number") ": " (get issue "title") "\n\n"
       (get issue "body")))

(defn -main [& args]
  (let [{:keys [issue repo provider branch model]} (parse-args args)
        cwd (System/getProperty "user.dir")]
    (when-not issue (throw (ex-info "Usage: cj run work-issue NUMBER [--provider claude|codex]" {:kind :invalid-input})))
    (when-not (provider-options provider)
      (throw (ex-info "provider must be claude or codex" {:kind :invalid-input :provider provider})))
    (when-not (str/blank? (git/git cwd "status" "--porcelain"))
      (throw (ex-info "Worktree has uncommitted changes" {:kind :dirty-worktree :cwd cwd})))
    (let [view (gh/issue-view issue (cond-> {:cwd cwd} repo (assoc :repo repo)))
          branch (or branch (str "issue-" issue "-" (slug (get view "title"))))
          base (str/trim (git/git cwd "rev-parse" "HEAD"))
          _ (git/git cwd "switch" "-c" branch)
          result (agent/run! (cond-> {:provider provider :cwd cwd :prompt (prompt view)
                                      :timeout-ms 3600000
                                      :provider-options (provider-options provider)}
                               model (assoc :model model)))]
      (when (= :completed (:status result))
        (git/git cwd "add" "--intent-to-add" "."))
      (cond-> {:issue issue :title (get view "title") :branch branch :base base
               :status (:status result) :provider provider :summary (:text result)
               :changes (git/status cwd) :diff-stat (git/diff-stat cwd base)
               :usage (:usage result) :cost-usd (:cost-usd result)}
        (:error result) (assoc :error (:error result))))))
