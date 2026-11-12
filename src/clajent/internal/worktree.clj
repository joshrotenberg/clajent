(ns clajent.internal.worktree
  "Git worktrees for engine runs that change files: one made per session,
  beside the main checkout, and settled after each run by committing what it
  changed. Git runs as the repository's configured user, hooks included."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]))

(defn- invalid [message data]
  (throw (ex-info message (assoc data :clajent.mcp/invalid true))))

(def ^:dynamic *git-timeout-ms*
  "A deadline for each run-git, in ms; nil is none."
  nil)

(def settle-timeout-ms
  "The deadline for each git command that settles a run."
  60000)

(defn run-git
  "git args in dir: {:exit :out :err}. Past *git-timeout-ms* git is killed and
  the exit is -1, with the timeout in :err; reading its output is bounded by
  the same deadline, so a descendant holding a pipe open cannot hang it (what
  could not be read is \"\", noted in :err). Only git itself is killed, not
  processes a hook started."
  [dir & args]
  (let [pb (doto (ProcessBuilder. ^java.util.List (into ["git"] args))
             (.directory (io/file dir))
             (.redirectInput (java.lang.ProcessBuilder$Redirect/from (io/file "/dev/null"))))
        p (.start pb)
        out (future (slurp (.getInputStream p)))
        err (future (slurp (.getErrorStream p)))
        deadline (when *git-timeout-ms* (+ (System/currentTimeMillis) *git-timeout-ms*))
        left #(max 0 (- deadline (System/currentTimeMillis)))]
    (cond
      (nil? deadline) {:exit (.waitFor p) :out @out :err @err}
      (.waitFor p ^long *git-timeout-ms* java.util.concurrent.TimeUnit/MILLISECONDS)
      (let [exit (.waitFor p)
            o (deref out (left) nil)
            e (deref err (left) nil)]
        (when-not (and o e)
          (future-cancel out) (future-cancel err))
        {:exit exit :out (or o "")
         :err (str (or e "") (when-not (and o e) "\n(output still open after the deadline; not read)"))})
      :else (do (.destroyForcibly p)
                (future-cancel out) (future-cancel err)
                {:exit -1 :out "" :err (str "timed out after " (quot *git-timeout-ms* 1000) "s")}))))

(defn- git
  "git args in dir, its output; a failure throws with git's message."
  [dir & args]
  (let [{:keys [exit out err]} (apply run-git dir args)]
    (when-not (zero? exit)
      (throw (ex-info (str "git " (str/join " " args) " failed: " (str/trim (str err out)))
                      {:dir dir :args (vec args) :exit exit})))
    out))

(defn- main-checkout
  "The main worktree of the repository dir is in."
  [dir]
  (some-> (re-find #"(?m)^worktree (.+)$" (git dir "worktree" "list" "--porcelain")) second))

(defn location
  "Where branch's worktree goes for the repository dir is in:
  REPO.worktrees/<branch, with / as ->, beside the main checkout REPO."
  [dir branch]
  (let [main (io/file (main-checkout dir))]
    (.getPath (io/file (.getParentFile main) (str (.getName main) ".worktrees") (str/replace branch "/" "-")))))

(defn remove!
  "Remove the worktree wt, {:repo :path :branch}, and its branch; what is
  already gone is skipped. Both are tried; throws, naming what is left
  behind, when a git command failed and its target remains."
  [{:keys [repo path branch]}]
  (let [w (run-git repo "worktree" "remove" "--force" path)
        b (run-git repo "branch" "-D" branch)
        left (cond-> []
               (and (not (zero? (:exit w))) (.exists (io/file path)))
               (conj (str "the worktree " path ": " (str/trim (:err w))))
               (and (not (zero? (:exit b)))
                    (zero? (:exit (run-git repo "show-ref" "--verify" "--quiet" (str "refs/heads/" branch)))))
               (conj (str "the branch " branch ": " (str/trim (:err b)))))]
    (when (seq left)
      (throw (ex-info (str "left " (str/join " and " left)) {:repo repo :path path :branch branch})))
    nil))

(defn worktree-of?
  "Whether path is a linked worktree of the repository repo, not its main
  checkout, with branch checked out, and whose directory is now of that
  repository (a stale registration over another repository fails)."
  [repo path branch]
  (let [{:keys [exit out]} (run-git repo "worktree" "list" "--porcelain")
        canon #(.getCanonicalPath (io/file %))
        common (fn [dir]
                 (let [r (run-git dir "rev-parse" "--git-common-dir")]
                   (when (zero? (:exit r))
                     (.getCanonicalPath (.toFile (.resolve (.toPath (io/file dir)) (str/trim (:out r))))))))
        entries (when (zero? exit) (rest (str/split out #"\n\n+")))]
    (boolean
     (and
      (some? (common path)) (= (common path) (common repo))
      (some (fn [entry]
             (let [lines (str/split-lines entry)
                   wt (some #(second (re-matches #"worktree (.+)" %)) lines)]
               (and wt (= (canon wt) (canon path))
                    (some #(= % (str "branch refs/heads/" branch)) lines))))
           entries)))))

(defn create!
  "Add a worktree for a new branch from base (default HEAD) of the
  repository cwd is in, at `location`. An existing branch or directory is
  an error. Returns {:repo cwd :path :branch :base :base-sha}."
  [{:keys [cwd branch base]}]
  (when-not (zero? (:exit (run-git cwd "rev-parse" "--is-inside-work-tree")))
    (invalid "worktree needs cwd in a git repository" {:cwd cwd}))
  (when-not (zero? (:exit (run-git cwd "check-ref-format" "--branch" branch)))
    (invalid (str "worktree branch " (pr-str branch) " is not a valid branch name") {:branch branch}))
  (when (zero? (:exit (run-git cwd "show-ref" "--verify" "--quiet" (str "refs/heads/" branch))))
    (invalid (str "worktree branch " branch " already exists") {:branch branch}))
  (let [base (or base "HEAD")
        {:keys [exit out]} (run-git cwd "rev-parse" "--verify" "--quiet" (str base "^{commit}"))
        _ (when-not (zero? exit) (invalid (str "worktree base " base " is not a commit") {:base base}))
        sha (str/trim out)
        path (location cwd branch)]
    (when (.exists (io/file path))
      (invalid (str "worktree directory " path " already exists") {:path path}))
    (try (git cwd "worktree" "add" "--quiet" "-b" branch path sha)
         (catch Exception e
           ;; a failing hook can leave the branch and directory behind; clean
           ;; up only what is ours, never a directory another run made
           (throw (try (cond
                         (worktree-of? cwd path branch)
                         (remove! {:repo cwd :path path :branch branch})
                         (zero? (:exit (run-git cwd "show-ref" "--verify" "--quiet" (str "refs/heads/" branch))))
                         (git cwd "branch" "-D" branch))
                       e
                       (catch Exception r
                         (ex-info (str (ex-message e) "; " (ex-message r)) (or (ex-data e) {}) e))))))
    {:repo cwd :path (.getCanonicalPath (io/file path)) :branch branch :base base :base-sha sha}))

(defn- commits [path base-sha]
  (vec (for [line (str/split-lines (git path "log" "--format=%H%x09%s" (str base-sha "..HEAD")))
             :when (not (str/blank? line))
             :let [[sha subject] (str/split line #"\t" 2)]]
         {:sha sha :subject subject})))

(defn- dirty? [path]
  (not (str/blank? (git path "status" "--porcelain"))))

(defn settle!
  "After a run in worktree wt: when commit? and it has changes, commit them
  all with message. Returns {:path :branch :base :commit (this run's, or nil)
  :commits (the branch's since its base, newest first) :dirty}, with :error
  when git failed or ran past its deadline (a refused commit), and
  :error-step, :commit (git add or commit) or :inspect, for the step that
  failed. On a timeout only git itself is killed, not processes a hook started."
  [{:keys [path branch base base-sha]} commit? message]
  (let [info {:path path :branch branch :base base}
        step (volatile! :inspect)]
    (binding [*git-timeout-ms* settle-timeout-ms]
      (try
        (let [commit (when (and commit? (dirty? path))
                       (vreset! step :commit)
                       (git path "add" "-A")
                       (git path "commit" "--quiet" "-m" message)
                       (vreset! step :inspect)
                       (str/trim (git path "rev-parse" "HEAD")))]
          (assoc info :commit commit :commits (commits path base-sha) :dirty (dirty? path)))
        (catch Exception e
          (assoc info :error (ex-message e) :error-step @step
                 :dirty (try (dirty? path) (catch Exception _ true))))))))
