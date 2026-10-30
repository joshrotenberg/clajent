(ns clajent.worktree
  "Git worktrees as plain data, so that each agent that writes works in its
  own checkout. Every function takes a required cwd first: an absolute
  directory in the repository, the main checkout or any of its worktrees.
  Paths are absolute.

  A claim records that a process is using a worktree. It is git worktree lock
  with the reason \"cj pid=PID started=INSTANT what=WHAT\"; the main checkout,
  which git cannot lock, keeps the same text in the file cj-claim in the
  repository's common git directory. A claim whose process is gone (its pid is
  not running, or is running with another start instant, the check
  clajent.durable makes for run owners) is stale: list reports it with
  :claimed? false and claim! takes it over. A lock cj did not write counts as
  claimed by an unknown owner. Claims are advisory between cj processes;
  git itself refuses to remove or prune a locked worktree."
  (:refer-clojure :exclude [find list])
  (:require [clajent.gh :as gh]
            [clajent.git :as git]
            [clajent.internal.liveness :as liveness]
            [clajent.internal.tools :as tools]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.nio.file FileAlreadyExistsException Files OpenOption StandardOpenOption)))

(defn- canonical [path] (.getCanonicalPath (io/file path)))

(defn- absolute! [path argument]
  (tools/text! path argument)
  (when-not (.isAbsolute (io/file path))
    (tools/invalid! (str (name argument) " must be an absolute path") {:argument argument :path path})))

(defn- parse-entry [attributes]
  (reduce (fn [m attribute]
            (let [[k v] (str/split attribute #" " 2)]
              (case k
                "worktree" (assoc m :path v)
                "HEAD" (assoc m :head v)
                "branch" (assoc m :branch (str/replace-first v #"^refs/heads/" ""))
                "detached" (assoc m :detached? true)
                "bare" (assoc m :bare? true)
                "locked" (assoc m :lock (or v ""))
                "prunable" (assoc m :prunable? true)
                m)))
          {} attributes))

(defn parse-list
  "Parse `git worktree list --porcelain -z` into one map per worktree, in git's
  order (the main worktree first): :path, :head, :branch (without refs/heads/),
  and :detached?, :bare?, :prunable? and :lock (the lock reason, \"\" without
  one) when present."
  [text]
  (->> (str/split text #"\u0000\u0000")
       (remove str/blank?)
       (mapv #(parse-entry (str/split % #"\u0000")))))

(defn- entries [cwd]
  (parse-list (git/git cwd "worktree" "list" "--porcelain" "-z")))

(defn main-path
  "The main worktree's path (for a bare repository, the repository's)."
  [cwd]
  (:path (first (entries cwd))))

(defn default-root
  "REPO.worktrees beside the main checkout REPO, where worktrees go by default."
  [cwd]
  (let [main (io/file (main-path cwd))]
    (.getPath (io/file (.getParentFile main) (str (.getName main) ".worktrees")))))

(defn default-path
  "The default location of worktree name: default-root/name."
  [cwd name]
  (.getPath (io/file (default-root cwd) name)))

(def ^:private claim-pattern #"cj pid=(\d+)(?: started=(\S+))? what=(.*)")

(defn owner
  "The owner a claim's text records: {:pid :started :what :live?} for a cj
  claim (:started only when recorded), {:reason text} for a lock cj did not
  write."
  [text]
  (if-let [[_ pid started what] (re-matches claim-pattern text)]
    (let [pid (parse-long pid)]
      (cond-> {:pid pid :what what :live? (liveness/alive? pid started)}
        started (assoc :started started)))
    {:reason text}))

(defn- claimed? [owner]
  (boolean (and owner (not (false? (:live? owner))))))

(defn- describe [{:keys [pid started what reason] :as owner}]
  (cond
    pid (str "pid " pid (when-not (str/blank? what) (str " (" what ")")) (when started (str ", started " started)))
    owner (str "a lock cj did not write" (when-not (str/blank? reason) (str ": " reason)))
    :else "another process"))

(defn- claimed-error [{:keys [path branch owner]}]
  (ex-info (str "Worktree " path " is claimed by " (describe owner))
           (cond-> {:kind :worktree-claimed :path path :owner owner}
             branch (assoc :branch branch))))

(defn- common-dir [cwd]
  (str/trim (git/git cwd "rev-parse" "--path-format=absolute" "--git-common-dir")))

(defn- main-claim-file [cwd] (io/file (common-dir cwd) "cj-claim"))

(defn- read-main-claim [cwd]
  (let [f (main-claim-file cwd)]
    (when (.isFile f) (str/trim (slurp f)))))

(defn- status-of [{:keys [path prunable?]}]
  (when-not prunable?
    (try (git/status path) (catch Exception _ nil))))

(defn list
  "Every worktree of the repository except a bare one, the main checkout
  first:

    {:path \"/abs/repo.worktrees/b\" :branch \"b\" :head \"<sha>\" :main? false
     :dirty? false                      ; tracked changes or untracked files
     :upstream \"origin/b\" :ahead 1 :behind 0  ; only with an upstream
     :claimed? true :owner {:pid 123 :started \"...\" :what \"work-issue 17\" :live? true}}

  :branch is nil and :detached? true on a detached HEAD. :owner is there
  whenever a claim or lock is, stale ones included (:live? false, with
  :claimed? false). A worktree whose directory is gone has :prunable? true and
  no :dirty?."
  [cwd]
  (let [main-claim (read-main-claim cwd)]
    (vec (for [[i e] (map-indexed vector (entries cwd))
               :when (not (:bare? e))
               :let [main? (zero? i)
                     o (some-> (if main? main-claim (:lock e)) owner)
                     s (status-of e)
                     upstream (get-in s [:branch :upstream])]]
           (cond-> {:path (:path e) :branch (:branch e) :head (:head e) :main? main? :claimed? (claimed? o)}
             (:detached? e) (assoc :detached? true)
             o (assoc :owner o)
             (:prunable? e) (assoc :prunable? true)
             s (assoc :dirty? (boolean (or (seq (:changes s)) (seq (:untracked s)))))
             upstream (assoc :upstream upstream :ahead (get-in s [:branch :ahead]) :behind (get-in s [:branch :behind])))))))

(defn find
  "The list entry of the worktree on :branch, or at the absolute :path; nil
  when there is none. A worktree whose directory is gone (:prunable? in list)
  is left out, since it cannot be used; prune! drops its record."
  [cwd {:keys [branch path]}]
  (let [usable #(remove :prunable? (list cwd))]
    (cond
      path (do (absolute! path :path)
               (let [target (canonical path)]
                 (first (filter #(= target (canonical (:path %))) (usable)))))
      branch (first (filter #(= branch (:branch %)) (usable)))
      :else (tools/invalid! "find needs :branch or :path" {}))))

(defn- gone-note [{:keys [prunable?]}]
  (when prunable? ", a worktree whose directory is gone; cj worktree prune drops its record"))

(defn- git-exit [cwd & args]
  (:exit (tools/run "git" (vec args) {:cwd cwd :ok-exits #{0 1}})))

(defn branch-exists?
  "Whether the local branch exists."
  [cwd branch]
  (zero? (git-exit cwd "show-ref" "--verify" "--quiet" (str "refs/heads/" branch))))

(defn- branch-name! [cwd branch]
  (tools/operand! branch :branch)
  (try (git/git cwd "check-ref-format" "--branch" branch)
       (catch clojure.lang.ExceptionInfo _
         (tools/invalid! (str "Not a valid branch name: " (pr-str branch)) {:argument :branch :branch branch}))))

(defn create!
  "Create a worktree on branch and return its list entry with :created? true.
  A local branch that exists is checked out as it is; otherwise the branch is
  created from :base (default HEAD), tracking it when :track? is true (for a
  remote-tracking base such as origin/b). :path (absolute) defaults to
  (default-path cwd branch). Throws :already-exists when path exists, when the
  branch is checked out in another worktree, or when the branch exists and
  :base is given."
  [cwd {:keys [branch base path track?]}]
  (branch-name! cwd branch)
  (some-> path (absolute! :path))
  (let [path (or path (default-path cwd branch))
        exists? (branch-exists? cwd branch)]
    (when (.exists (io/file path))
      (throw (ex-info (str "Worktree path already exists: " path) {:kind :already-exists :path path})))
    (when-let [other (and exists? (first (filter #(= branch (:branch %)) (list cwd))))]
      (throw (ex-info (str "Branch " branch " is checked out in " (:path other) (gone-note other))
                      (cond-> {:kind :already-exists :branch branch :path (:path other)}
                        (:prunable? other) (assoc :prunable? true :hint "cj worktree prune")))))
    (when (and exists? base)
      (throw (ex-info (str "Branch " branch " already exists; omit the base to check it out")
                      {:kind :already-exists :branch branch :base base})))
    (when base (tools/operand! base :base))
    (if exists?
      (git/git cwd "worktree" "add" "-q" path branch)
      (apply git/git cwd (concat ["worktree" "add" "-q"] (when track? ["--track"])
                                 ["-b" branch path (or base "HEAD")])))
    (assoc (find cwd {:path path}) :created? true)))

(defn- entry! [cwd path]
  (absolute! path :path)
  (let [target (canonical path)
        e (first (filter #(= target (canonical (:path %))) (list cwd)))]
    (cond
      (nil? e) (throw (ex-info (str "Not a worktree of this repository: " path) {:kind :worktree-not-found :path path}))
      (:prunable? e) (throw (ex-info (str "Not a usable worktree: " (:path e) (gone-note e))
                                     {:kind :worktree-not-found :path (:path e) :prunable? true :hint "cj worktree prune"}))
      :else e)))

(defn- claim-text [what]
  (let [{:keys [pid started]} (liveness/current)]
    (str "cj pid=" pid (when started (str " started=" started))
         " what=" (str/trim (str/replace (str what) #"\s+" " ")))))

(defn- unlock! [cwd {:keys [path main?]}]
  (if main?
    (io/delete-file (main-claim-file cwd) true)
    (git/git cwd "worktree" "unlock" path)))

(defn- lock-text
  "The text of the claim on entry's worktree as it is now (the lock reason,
  \"\" for a lock without one, or the main checkout's claim file), or nil."
  [cwd {:keys [path main?]}]
  (if main?
    (read-main-claim cwd)
    (let [target (canonical path)]
      (:lock (first (filter #(= target (canonical (:path %))) (entries cwd)))))))

(defn- claimed-by [entry text]
  (claimed-error (assoc entry :owner (some-> text owner))))

(defn- drop-claim!
  "Remove the claim entry's :owner records, which the caller has decided to
  replace. entry comes from list, which runs git status in every worktree, so
  the claim is read again first; when another process has replaced it since,
  throw :worktree-claimed naming that owner instead, unless force?."
  [cwd entry force?]
  (when (:owner entry)
    (when-let [now (lock-text cwd entry)]
      (when-not (or force? (= (dissoc (:owner entry) :live?) (dissoc (owner now) :live?)))
        (throw (claimed-by entry now)))
      ;; Another process may unlock it between the read and here; what
      ;; follows, a lock or git worktree remove, then decides.
      (try (unlock! cwd entry) (catch clojure.lang.ExceptionInfo _ nil)))))

(defn claim!
  "Claim the worktree at path for this process, with what saying what for, and
  return its list entry. Throws :worktree-claimed, naming the owner, when a
  live process or a lock cj did not write holds it, unless :force?; a stale
  claim is taken over. A claim this process already holds is held: claim!
  throws for it as well."
  [cwd path {:keys [what force?]}]
  (let [entry (entry! cwd path)
        text (claim-text what)
        ;; Another process can claim between the check and the lock; the lock
        ;; then fails, and the error names that owner.
        taken (fn [e] (throw (if-let [now (lock-text cwd entry)] (claimed-by entry now) e)))]
    (when (and (:claimed? entry) (not force?)) (throw (claimed-error entry)))
    (drop-claim! cwd entry force?)
    (if (:main? entry)
      (try (Files/write (.toPath (main-claim-file cwd)) (.getBytes (str text "\n") "UTF-8")
                        (into-array OpenOption [StandardOpenOption/CREATE_NEW StandardOpenOption/WRITE]))
           (catch FileAlreadyExistsException e (taken e)))
      (try (git/git cwd "worktree" "lock" "--reason" text (:path entry))
           (catch clojure.lang.ExceptionInfo e (taken e))))
    ;; Two processes taking over one stale claim can both pass drop-claim!'s
    ;; second read; the one whose claim the other replaced stops here.
    (let [now (lock-text cwd entry)]
      (when-not (= text now) (throw (claimed-by entry now))))
    (find cwd {:path path})))

(defn- mine? [owner]
  (let [{:keys [pid started]} (liveness/current)]
    (and (= pid (:pid owner)) (= started (:started owner)))))

(defn release!
  "Release this process's claim on the worktree at path. Returns true when a
  claim was released, false when there is none or another process holds it,
  which is left as it is."
  [cwd path]
  (let [entry (find cwd {:path path})]
    (if (and entry (:owner entry) (mine? (:owner entry)))
      (do (unlock! cwd entry) true)
      false)))

(defn remove!
  "Remove the worktree at path, and with :delete-branch its branch: :merged
  (git branch -d, which refuses a branch not merged into HEAD or its upstream)
  or :force (git branch -D, for a squash-merged branch). Refuses the main
  checkout (:invalid-input), and unless :force? a dirty worktree
  (:dirty-worktree) or a claimed one (:worktree-claimed). A stale claim is
  released first, unless another process has taken it over meanwhile
  (:worktree-claimed). Returns {:path :branch :branch-deleted?}, with
  :branch-error when the branch could not be deleted."
  [cwd path {:keys [force? delete-branch]}]
  (let [entry (entry! cwd path)
        top (main-path cwd)
        branch (:branch entry)]
    (when (:main? entry) (tools/invalid! "The main checkout cannot be removed" {:path path}))
    (when (and (:claimed? entry) (not force?)) (throw (claimed-error entry)))
    (when (and (:dirty? entry) (not force?))
      (throw (ex-info (str "Worktree has uncommitted changes: " (:path entry))
                      {:kind :dirty-worktree :path (:path entry) :branch branch})))
    ;; git worktree remove refuses a worktree locked after this.
    (drop-claim! cwd entry force?)
    (apply git/git top (concat ["worktree" "remove"] (when force? ["--force"]) [(:path entry)]))
    (let [deleted (when (and branch delete-branch)
                    (try (git/git top "branch" (if (= :force delete-branch) "-D" "-d") branch) nil
                         (catch clojure.lang.ExceptionInfo e
                           (str/trim (str (:stderr (ex-data e)))))))]
      (cond-> {:path (:path entry) :branch branch
               :branch-deleted? (boolean (and branch delete-branch (nil? deleted)))}
        deleted (assoc :branch-error deleted)))))

(defn- default-branches
  "The branches the remotes name as their default (refs/remotes/REMOTE/HEAD)."
  [cwd]
  (set (remove str/blank? (map str/trim (str/split-lines
                                         (git/git cwd "for-each-ref" "--format=%(symref:lstrip=3)" "refs/remotes/*/HEAD"))))))

(defn prune!
  "Run git worktree prune, which drops the records of worktrees whose
  directory is gone (locked ones are kept), and return {:pruned [path]}.

  With :merged?, a function of {:branch :head :path}, also remove every
  worktree other than the main checkout for which (merged? candidate) is
  true, with its branch (git branch -D). Local branches no worktree has are
  left alone. Never touched: the worktree that contains cwd, one on a branch a
  remote names as its default (refs/remotes/REMOTE/HEAD), and a claimed or
  dirty one. Adds :removed [{:path :branch}] and :kept [{:path :branch
  :reason :current|:default-branch|:claimed|:dirty}] for the merged ones left
  in place, and :errors [{:path :branch :message :kind}] for those that
  merged? or the removal failed on; the others are still removed. :dry-run?
  reports the same without changing anything (and without pruning)."
  ([cwd] (prune! cwd {}))
  ([cwd {:keys [merged? dry-run?]}]
   (let [before (list cwd)
         pruned (mapv :path (filter :prunable? before))
         _ (when-not dry-run? (git/git cwd "worktree" "prune"))]
     (if-not merged?
       {:pruned pruned}
       (let [current (canonical (str/trim (git/git cwd "rev-parse" "--show-toplevel")))
             defaults (default-branches cwd)
             results (vec (for [c before
                                :when (not (or (:main? c) (:prunable? c) (nil? (:branch c))))
                                :let [where (select-keys c [:path :branch])]]
                            (try
                              (when (merged? (select-keys c [:path :branch :head]))
                                (cond
                                  (= current (canonical (:path c))) {:kept (assoc where :reason :current)}
                                  (defaults (:branch c)) {:kept (assoc where :reason :default-branch)}
                                  (:claimed? c) {:kept (assoc where :reason :claimed :owner (:owner c))}
                                  (:dirty? c) {:kept (assoc where :reason :dirty)}
                                  dry-run? {:removed where}
                                  :else {:removed (select-keys (remove! cwd (:path c) {:delete-branch :force})
                                                               [:path :branch :branch-deleted? :branch-error])}))
                              (catch Exception e
                                {:error (cond-> (assoc where :message (ex-message e))
                                          (:kind (ex-data e)) (assoc :kind (:kind (ex-data e))))}))))]
         (cond-> {:pruned pruned
                  :removed (vec (keep :removed results))
                  :kept (vec (keep :kept results))}
           (some :error results) (assoc :errors (vec (keep :error results)))))))))

(defn with-worktree
  "Find the worktree at :path or on :branch, or create one (create! with
  :branch, :base, :path and :track?), claim it for :what, call (f entry), release the
  claim, and return f's value. entry is the claimed list entry with
  :created? true when this call created it. A worktree that is found is used
  as it is, whatever :base says. :path alone must name an existing worktree
  (:worktree-not-found). :force? takes over a claim a live process holds.
  With :keep? false the worktree is removed afterwards when it is clean; the
  default keeps it."
  [cwd {:keys [branch path what force? keep?] :or {keep? true} :as options} f]
  (let [found (cond path (find cwd {:path path}) branch (find cwd {:branch branch}))
        entry (or found
                  (if branch
                    (create! cwd (select-keys options [:branch :base :path :track?]))
                    (entry! cwd path)))
        claimed (assoc (claim! cwd (:path entry) {:what what :force? force?}) :created? (nil? found))]
    (try
      (f claimed)
      (finally
        (release! cwd (:path claimed))
        (when-not keep?
          (when-let [now (find cwd {:path (:path claimed)})]
            (when-not (or (:main? now) (:dirty? now) (:claimed? now))
              (remove! cwd (:path now) {}))))))))

(defn- pr-number [url]
  (some->> url (re-find #"/pull/(\d+)") second parse-long))

(defn- symlink-on
  "The first path along rel, a relative path under dir, that is a symbolic
  link in dir, or nil."
  [dir rel]
  (let [parts (str/split rel #"/")]
    (some #(let [p (str/join "/" (take % parts))]
             (when (Files/isSymbolicLink (.toPath (io/file dir p))) p))
          (range 1 (inc (count parts))))))

(defn prepare!
  "Start work on a new branch with its draft pull request open before any
  implementation: create a worktree for :branch from :base (create!, default
  HEAD, at :path or the default path), make a kickoff commit with :message
  (default \"chore: start BRANCH\"), push the branch to :remote (default
  origin) with its upstream set, and open a draft pull request with gh pr
  create, titled :title with body :body, against :pr-base (default the
  repository's default branch), in :repo (OWNER/REPO) when given. :gh holds
  clajent.gh/run's :binary and :env. The kickoff commit is empty unless
  :files, a map of repository-relative path to text, names files to write
  and add (git add -f) before it; they replace any the base has. A path that
  runs through a symbolic link in the base is :invalid-input, as writing it
  would change the link's target.

  Returns {:path :branch :base :kickoff :remote :pr {:number :url}}. A failure
  after the worktree exists, of any kind, rethrows as ex-info with :created,
  what had been done ({:path :branch :kickoff :pushed?}), so the caller can
  clean up."
  [cwd {:keys [branch base path message remote title body pr-base repo gh files]
        :or {remote "origin"}}]
  (tools/text! title :title)
  (when-not (string? body) (tools/invalid! "body must be a string" {:argument :body}))
  (tools/operand! remote :remote)
  (doseq [[rel text] files]
    (when-not (and (string? rel) (not (str/blank? rel)) (not (.isAbsolute (io/file rel)))
                   (not-any? #{".."} (str/split rel #"/")) (string? text))
      (tools/invalid! "files must map relative paths inside the repository to text" {:argument :files :path rel})))
  (let [base-sha (git/resolve-commit cwd (or base "HEAD"))
        {wt :path} (create! cwd {:branch branch :base base-sha :path path})
        done (atom {:path wt :branch branch :pushed? false})]
    (try
      (doseq [[rel _] files]
        (when-let [link (symlink-on wt rel)]
          (tools/invalid! (str rel " runs through the symbolic link " link " in the base") {:argument :files :path rel :link link})))
      (doseq [[rel text] files]
        (let [f (io/file wt rel)]
          (io/make-parents f)
          (spit f text :encoding "UTF-8")))
      (when (seq files) (apply git/git wt "add" "-f" "--" (keys files)))
      (git/git wt "commit" "-q" "--allow-empty" "-m" (or message (str "chore: start " branch)))
      (swap! done assoc :kickoff (git/resolve-commit wt "HEAD"))
      (git/git wt "push" "-q" "-u" remote (str "refs/heads/" branch ":refs/heads/" branch))
      (swap! done assoc :pushed? true)
      ;; gh pr create prints the new pull request's URL as its last line.
      (let [out (:out (gh/run (vec (concat ["pr" "create" "--draft" "--head" branch "--title" title "--body" body]
                                           (when pr-base ["--base" pr-base])
                                           (when repo ["--repo" repo])))
                              (merge (select-keys gh [:binary :env]) {:cwd wt})))
            url (last (remove str/blank? (map str/trim (str/split-lines (str out)))))]
        {:path wt :branch branch :base base-sha :kickoff (:kickoff @done) :remote remote
         :pr {:number (pr-number url) :url url}})
      ;; Not only ExceptionInfo: an IOException from writing :files leaves the worktree too.
      (catch Exception e
        (throw (ex-info (str "Preparing " branch " failed after its worktree was created: " (or (ex-message e) (str (class e))))
                        (merge {:kind :failed} (ex-data e) {:created @done}) e))))))
