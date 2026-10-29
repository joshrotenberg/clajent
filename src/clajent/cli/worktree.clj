(ns clajent.cli.worktree
  "cj worktree: the repository's git worktrees as EDN, over clajent.worktree.

  NAME is a branch checked out in a worktree, a worktree's directory name
  under the default root (REPO.worktrees beside the main checkout), or a
  worktree's path. Pull request state comes from gh pr list --head BRANCH. A
  branch counts as merged when one of its merged pull requests has the
  branch's tip as its head commit or in its history, which covers merge
  commits and squash merges alike, and leaves a branch with commits added
  after the merge alone."
  (:require [clajent.gh :as gh]
            [clajent.internal.tools :as tools]
            [clajent.worktree :as worktree]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def usage
  "cj worktree list
cj worktree new NAME [--base REF]
cj worktree path NAME
cj worktree rm NAME [--force] [--delete-branch]
cj worktree prune [--merged] [--dry-run]")

(defn- invalid! [message]
  (throw (ex-info message {:kind :invalid-input :hint usage})))

(def ^:private flags
  {"--base" :base "--force" :force? "--delete-branch" :delete-branch? "--merged" :merged? "--dry-run" :dry-run?})

(def ^:private valued #{:base})

(defn parse-args
  "[positionals options] from cj worktree arguments after the subcommand."
  [args]
  (loop [[a & more] args pos [] opts {}]
    (cond
      (nil? a) [pos opts]
      (str/starts-with? a "--")
      (let [[f inline] (str/split a #"=" 2)
            k (or (flags f) (invalid! (str "Unknown option " f)))]
        (cond
          (not (valued k)) (if inline (invalid! (str f " takes no value")) (recur more pos (assoc opts k true)))
          inline (recur more pos (assoc opts k inline))
          (first more) (recur (rest more) pos (assoc opts k (first more)))
          :else (invalid! (str f " needs a value"))))
      :else (recur more (conj pos a) opts))))

(defn- canonical [path] (.getCanonicalPath (io/file path)))

(defn resolve-name
  "The list entry NAME refers to (see the namespace docstring), or throw
  :worktree-not-found."
  [cwd name]
  (let [entries (worktree/list cwd)
        at (fn [p] (let [c (canonical p)] (first (filter #(= c (canonical (:path %))) entries))))
        f (io/file name)]
    (or (first (filter #(= name (:branch %)) entries))
        (at (worktree/default-path cwd name))
        (at (.getPath (if (.isAbsolute f) f (io/file cwd name))))
        (throw (ex-info (str "No worktree named " (pr-str name)) {:kind :worktree-not-found :name name :hint "cj worktree list"})))))

(defn- contains-commit? [cwd ancestor descendant]
  (and (string? descendant)
       (or (= ancestor descendant)
           (zero? (:exit (tools/run "git" ["merge-base" "--is-ancestor" ancestor descendant]
                                    {:cwd cwd :ok-exits #{0 1 128}}))))))

(def pr-fields ["number" "state" "isDraft" "url" "headRefOid"])

(defn- prs [cwd branch state]
  (gh/pr-list {:cwd cwd :head branch :state state :limit 20 :fields pr-fields}))

(defn merged-pr
  "The first of prs (gh pr list rows) that is merged with tip as its head
  commit or in its history, or nil."
  [cwd tip prs]
  (first (filter #(and (= "MERGED" (get % "state")) (contains-commit? cwd tip (get % "headRefOid"))) prs)))

(defn- pr-summary [p]
  {:number (get p "number") :state (keyword (str/lower-case (str (get p "state"))))
   :draft? (boolean (get p "isDraft")) :url (get p "url")})

(defn list-worktrees
  "Every worktree (clajent.worktree/list), each one other than the main
  checkout with :pr, its newest pull request (nil without one), and :merged?.
  When gh fails they are left out and :warnings says why."
  [cwd]
  (let [entries (worktree/list cwd)
        failure (atom nil)
        annotate (fn [{:keys [branch head main?] :as e}]
                   (if (or main? (nil? branch) @failure)
                     e
                     (try
                       (let [found (prs cwd branch "all")]
                         (assoc e :pr (some-> (first found) pr-summary)
                                :merged? (boolean (merged-pr cwd head found))))
                       (catch clojure.lang.ExceptionInfo ex
                         (reset! failure (str "gh pr list failed; :pr and :merged? are left out: " (ex-message ex)))
                         e))))
        annotated (mapv annotate entries)]
    (cond-> {:root (worktree/default-root cwd) :worktrees annotated}
      @failure (assoc :warnings [@failure]))))

(defn merged?
  "Whether candidate's :branch has a merged pull request whose head has the
  branch's :head (see merged-pr)."
  [cwd {:keys [branch head]}]
  (boolean (merged-pr cwd head (prs cwd branch "merged"))))

(defn command
  "Run `cj worktree SUBCOMMAND ARGS...` in cwd and return EDN data, or for
  path, the path as a string."
  [cwd [sub & args]]
  (let [[pos opts] (parse-args args)
        one! #(if (= 1 (count pos)) (first pos) (invalid! (str "cj worktree " sub " needs one NAME")))
        none! #(when (seq pos) (invalid! (str "cj worktree " sub " takes no NAME")))]
    (case sub
      "list" (do (none!) (list-worktrees cwd))
      "new" (worktree/create! cwd {:branch (one!) :base (:base opts)})
      "path" (:path (resolve-name cwd (one!)))
      "rm" (worktree/remove! cwd (:path (resolve-name cwd (one!)))
                             {:force? (:force? opts)
                              :delete-branch (when (:delete-branch? opts) (if (:force? opts) :force :merged))})
      "prune" (do (none!)
                  (cond-> (worktree/prune! cwd (cond-> {:dry-run? (:dry-run? opts)}
                                                 (:merged? opts) (assoc :merged? #(merged? cwd %))))
                    (:dry-run? opts) (assoc :dry-run? true)))
      (invalid! (if sub (str "Unknown worktree command: " sub) "cj worktree needs a command")))))
