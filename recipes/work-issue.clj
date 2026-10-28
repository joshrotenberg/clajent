(ns cj.recipes.work-issue
  "Work one GitHub issue with one provider turn on a new local branch; print the changes as EDN. Does not commit, push or open a PR.

  Run from a clean checkout of the repository. The recipe:

  1. Reads the issue with gh.
  2. Creates and switches to a branch (default issue-NUMBER-title-slug) from the
     current HEAD. It refuses to start on a dirty worktree.
  3. Runs one turn in the checkout that may edit files and run commands. Claude
     gets acceptEdits with Bash allowed, so it can run builds and tests without
     prompts. Codex gets the workspace-write sandbox with never approval.
  4. Returns:

     {:issue 17 :title \"...\" :branch \"issue-17-...\"
      :status :completed             ; provider status, not acceptance
      :summary \"provider's final message\"
      :changes {...}                 ; clajent.git/status of the worktree
      :diff-stat [...]               ; against the starting HEAD
      :usage {...} :cost-usd 0.85}

  When the turn completes, new files are marked with git add --intent-to-add so
  they appear in :diff-stat; their content is not staged.

  Review the diff and run the checks yourself before committing. Everything is
  left uncommitted on the branch so you decide what to keep."
  {:cj/args [{:name :issue :type :int :positional true :required true :doc "Issue number"}
             {:name :provider :type :keyword :default :claude :doc "claude or codex"}
             {:name :repo :type :string :doc "OWNER/REPO when not the current repository"}
             {:name :branch :type :string :doc "Branch name (default issue-NUMBER-title-slug)"}
             {:name :model :type :string :doc "Provider model name"}]
   :cj/examples ["cj run work-issue 17"
                 "cj run work-issue 17 --provider codex --branch fix-17"]}
  (:require [clajent.core :as agent]
            [clajent.gh :as gh]
            [clajent.git :as git]
            [clojure.string :as str]))

(def provider-options
  {:claude {:permission-mode "acceptEdits" :allowed-tools ["Bash"] :max-turns 200}
   :codex {:sandbox "workspace-write" :approval-policy "never"}})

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

(defn -main [{:keys [issue repo provider branch model]}]
  (let [cwd (System/getProperty "user.dir")]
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
