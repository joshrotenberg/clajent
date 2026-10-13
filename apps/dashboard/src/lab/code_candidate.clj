(ns lab.code-candidate
  "App-owned Git candidate preparation and observation. No provider calls or promotion.
  Use only after the writer has stopped. A worktree is not a security sandbox."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str])
  (:import (java.nio.file Files LinkOption)
           (java.nio.file.attribute FileAttribute PosixFilePermission)
           (java.nio ByteBuffer)
           (java.nio.charset StandardCharsets CharacterCodingException)
           (java.security MessageDigest)))

(def check-names #{:dashboard/test :dashboard/build :library/jvm-test :library/bb-test})

(defn- fail! [reason message data]
  (throw (ex-info message (assoc data :reason reason))))

(defn- git-input
  [directory environment input args]
  ;; Do not let an inherited index/worktree override redirect the command.
  (let [env (merge (into {} (remove (fn [[k _]] (and (str/starts-with? k "GIT_")
                                                         (not (#{"GIT_CONFIG_GLOBAL" "GIT_CONFIG_NOSYSTEM"} k))))
                                   (System/getenv))) environment)
        result (apply shell/sh "git" "-c" "core.hooksPath=/dev/null"
                      "-c" "core.ignorecase=false" "-c" "core.filemode=true" "-c" "core.fsmonitor=false" "-C" (str directory)
                      (concat args [:env env :out-enc :bytes :in (or input "")]))]
    (when-not (zero? (:exit result))
      (fail! :git-failed "Candidate Git operation failed; inspect the retained checkout."
             {:exit (:exit result) :operation (first args) :stderr (:err result)}))
    (:out result)))

(defn- git [directory environment & args]
  (git-input directory environment nil args))

(defn- git-text [directory & args]
  (str/trim (String. ^bytes (apply git directory {} args) "UTF-8")))

(defn- canonical [path] (.getCanonicalPath (io/file path)))
(defn- exists? [path]
  (Files/exists (.toPath (io/file path)) (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])))
(defn- digest [bytes]
  (apply str (map #(format "%02x" (bit-and 255 %))
                 (.digest (MessageDigest/getInstance "SHA-256") ^bytes bytes))))

(defn- relative-path? [path]
  (and (string? path) (not (str/blank? path))
       (not (str/starts-with? path "/")) (not (str/includes? path "\\"))
       (not (str/includes? path "\u0000"))
       (every? #(not (contains? #{"" "." ".." ".git"} (str/lower-case %)))
               (str/split (str/replace path #"/$" "") #"/" -1))))

(defn- validate-task! [{:keys [repository base directory allowed-paths provider acceptance checks] :as task}]
  (when-not (and (string? repository) (.isAbsolute (io/file repository))
                 (string? directory) (.isAbsolute (io/file directory))
                 (string? base) (re-matches #"(?:[0-9a-f]{40}|[0-9a-f]{64})" base)
                 (vector? allowed-paths) (seq allowed-paths) (every? relative-path? allowed-paths)
                 (contains? #{:claude :codex} provider)
                 (string? acceptance) (not (str/blank? acceptance)) (<= (count acceptance) 2000)
                 (vector? checks) (seq checks) (every? check-names checks))
    (fail! :invalid-task "Use absolute roots, a full commit ID, literal relative allowed paths, a provider, acceptance and named checks." {}))
  task)

(declare capture!)

(defn prepare!
  "Create one detached worktree at the explicit commit. Does not clean/remove
  anything, run providers/checks, or change the source branch. Raw checkout must
  match its base tree before work starts (conversions are unsupported). Directory must not
  exist and must be outside the source checkout. Failure never retries."
  [task]
  (validate-task! task)
  (let [{:keys [repository base directory]} task
        repository (canonical repository) directory (canonical directory)]
    (when (or (exists? (:directory task)) (= repository directory)
              (.startsWith (.toPath (io/file directory)) (.toPath (io/file repository))))
      (fail! :invalid-directory "Candidate must be a new directory outside the source checkout." {}))
    (when-not (= repository (canonical (git-text repository "rev-parse" "--show-toplevel")))
      (fail! :invalid-repository "Repository must name its checkout root." {}))
    (when-not (= base (git-text repository "rev-parse" "--verify" (str base "^{commit}")))
      (fail! :invalid-base "Base must be the exact commit ID." {}))
    (git repository {} "worktree" "add" "--detach" directory base)
    (let [candidate {:repository repository :directory directory :base base
                     :git-dir (git-text directory "rev-parse" "--absolute-git-dir")
                     :task (select-keys task [:allowed-paths :provider :acceptance :checks])}
          baseline (capture! candidate)]
      (when-not (= :unchanged (:status baseline))
        (fail! :unsupported-checkout "Checkout conversions changed raw content before work began; candidate retained." {:directory directory}))
      candidate)))

(defn- verify-checkout! [{:keys [directory base git-dir]}]
  (when-not (and (= directory (canonical (git-text directory "rev-parse" "--show-toplevel")))
                 (= git-dir (git-text directory "rev-parse" "--absolute-git-dir"))
                 (= base (git-text directory "rev-parse" "HEAD")))
    (fail! :changed-checkout "Candidate identity or HEAD changed; no evidence was captured." {})))

(defn- nul-paths [bytes]
  (try
    (let [text (str (.decode (.newDecoder StandardCharsets/UTF_8) (ByteBuffer/wrap bytes)))]
      (vec (remove empty? (str/split text #"\u0000"))))
    (catch CharacterCodingException _
      (fail! :unsupported-path "Candidate paths must be valid UTF-8." {}))))
(defn- allowed? [allowed path]
  (some #(if (str/ends-with? % "/") (str/starts-with? path %) (= path %)) allowed))

(defn- exact-path-case? [root file]
  ;; Compare actual stored names; symlink ancestors are rejected first.
  (loop [parent root parts (seq (iterator-seq (.iterator (.relativize root file))))]
    (if-let [part (first parts)]
      (and (contains? (set (.list (.toFile parent))) (str part))
           (recur (.resolve parent part) (next parts)))
      true)))

(defn- snapshot-index! [directory env]
  ;; Hash raw bytes, not Git clean filters controlled by .gitattributes. The
  ;; candidate index is disposable; ordinary staging still belongs to its writer.
  (let [paths (distinct (nul-paths (git directory env "ls-files" "--cached" "--others" "--exclude-per-directory=.gitignore" "-z")))
        root (.toPath (io/file directory))]
    (doseq [path paths]
      (let [file (.toPath (io/file directory path))]
        (loop [parent (.getParent file)]
          (when (and parent (not= root parent))
            (when (Files/isSymbolicLink parent)
              (fail! :unsupported-path "Do not capture files through directory symlinks." {:path path}))
            (recur (.getParent parent))))
        (when (and (exists? (str file)) (not (exact-path-case? root file)))
          (fail! :unsupported-path "Path casing differs from the recorded name; inspect this rename explicitly." {:path path}))))
    (doseq [path paths]
      (let [file (.toPath (io/file directory path))]
        (if-not (exists? (str file))
          (git directory env "update-index" "--force-remove" "--" path)
          (let [link? (Files/isSymbolicLink file)
                mode (if link? "120000" (if (contains? (Files/getPosixFilePermissions file (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
                                                    PosixFilePermission/OWNER_EXECUTE) "100755" "100644"))]
            (when-not (or link? (Files/isRegularFile file (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])))
              (fail! :unsupported-path "Only ordinary files and leaf symlinks are supported; submodules/special files need separate handling." {:path path}))
            (let [content (if link? (.getBytes (str (Files/readSymbolicLink file)) "UTF-8") (Files/readAllBytes file))
                  blob (str/trim (String. ^bytes (git-input directory env content ["hash-object" "--no-filters" "-w" "--stdin"]) "UTF-8"))]
              (git directory env "update-index" "--add" "--replace" "--cacheinfo" (str mode "," blob "," path)))))))))

(defn capture!
  "Observe the stopped writer's candidate using a separate temporary Git index.
  Captures tracked edits/deletions and nonignored untracked files, without
  changing HEAD or the real index. Ignored files are inventoried, not captured.
  Raw bytes are hashed without clean filters. Leaf symlinks are recorded without
  reading targets; directory symlinks and submodules are unsupported.
  The Git tree and patch digest describe source content, not passed checks or
  acceptance. Git objects are local; retain! pins a captured result before long-lived use.
  Call only with an exclusively owned checkout and no concurrent writer."
  [{:keys [directory base task] :as candidate}]
  (verify-checkout! candidate)
  (let [index (Files/createTempFile "clajent-candidate-index-" ".tmp" (make-array FileAttribute 0))
        env {"GIT_INDEX_FILE" (str index)}]
    (try
      ;; Git needs either a valid index or no file; createTempFile reserves its name.
      (Files/delete index)
      (git directory env "read-tree" base)
      (snapshot-index! directory env)
      (let [tree (str/trim (String. ^bytes (git directory env "write-tree") "UTF-8"))
            paths (nul-paths (git directory env "diff" "--cached" "--name-only" "-z" "--no-renames" base "--"))
            patch (git directory env "diff" "--cached" "--no-color" "--binary" "--full-index" "--no-ext-diff" "--no-textconv" "--no-renames" base "--")
            violations (filterv #(not (allowed? (:allowed-paths task) %)) paths)
            ignored (nul-paths (git directory env "ls-files" "--others" "--ignored" "--exclude-per-directory=.gitignore" "-z"))]
        (verify-checkout! candidate)
        {:status (cond (seq violations) :outside-scope (empty? paths) :unchanged :else :captured)
         :base base :tree tree :changed-paths paths :outside-scope violations
         :ignored-paths ignored :diff-sha256 (digest patch) :diff-bytes (alength ^bytes patch)
         :diff (String. ^bytes patch "UTF-8")})
      (finally
        (Files/deleteIfExists index)
        (Files/deleteIfExists (.toPath (io/file (str index ".lock"))))))))


(defn assert-current!
  "Reject stale source evidence. This is a stopped-writer check, not a lock."
  [candidate receipt]
  (let [current (capture! candidate)]
    (when-not (and (= :captured (:status current))
                   (= (:base current) (:base receipt))
                   (= (:tree current) (:tree receipt)))
      (fail! :stale-candidate "Candidate changed or is no longer an in-scope change; capture it again." {}))
    current))

(defn retain!
  "Pin the captured tree under a unique local ref, without moving any branch or
  worktree HEAD. The new commit has the task's base as its sole parent."
  [{:keys [directory base] :as candidate} receipt]
  (assert-current! candidate receipt)
  (let [ref (str "refs/clajent/candidates/" (random-uuid))
        env {"GIT_AUTHOR_NAME" "Clajent" "GIT_AUTHOR_EMAIL" "clajent@localhost"
             "GIT_COMMITTER_NAME" "Clajent" "GIT_COMMITTER_EMAIL" "clajent@localhost"}
        commit (str/trim (String. ^bytes (git-input directory env nil
                               ["commit-tree" (:tree receipt) "-p" base "-m" "Clajent code candidate"]) "UTF-8"))]
    ;; Creation-only compare-and-swap. The ref keeps both commit and tree reachable.
    (git directory {} "update-ref" ref commit (apply str (repeat (count commit) "0")))
    (assoc receipt :commit commit :ref ref)))

(defn assert-retained!
  "Verify the retained source identity before trusting caller-owned evidence."
  [{:keys [directory base] :as candidate} retained]
  (let [{:keys [commit ref tree]} retained]
    (when-not (and (string? ref) (re-matches #"refs/clajent/candidates/[0-9a-f-]{36}" ref)
                   (string? commit) (re-matches #"(?:[0-9a-f]{40}|[0-9a-f]{64})" commit)
                   (= base (:base retained))
                   (= commit (git-text directory "rev-parse" "--verify" ref))
                   (= tree (git-text directory "rev-parse" (str commit "^{tree}")))
                   (= (str commit " " base) (git-text directory "rev-list" "--parents" "-n" "1" commit)))
      (fail! :invalid-retention "Retained candidate ref, tree or parent changed." {}))
    (assert-current! candidate retained)))

(defn verification-checkout!
  "Create a fresh checkout from the retained tree, never copying worker caches."
  [candidate retained directory]
  (assert-retained! candidate retained)
  (prepare! (merge (:task candidate)
                   {:repository (:repository candidate) :base (:commit retained)
                    :directory directory})))


(defn accept-ref!
  "Record acceptance under a local ref only. Does not merge, update a branch or
  restart the app. Caller must first validate checks and review, with all writers
  stopped. Reject an advanced/dirty source target; integration must check again."
  [candidate retained]
  (assert-retained! candidate retained)
  (let [repository (:repository candidate)
        target {:directory repository :base (:base candidate)
                :git-dir (git-text repository "rev-parse" "--absolute-git-dir")
                :task (:task candidate)}
        ref (str/replace-first (:ref retained) "refs/clajent/candidates/" "refs/clajent/accepted/")]
    (when-not (= :unchanged (:status (capture! target)))
      (fail! :dirty-target "Target has local changes; acceptance requires a clean pinned base." {}))
    (git repository {} "update-ref" ref (:commit retained) (apply str (repeat (count (:commit retained)) "0")))
    {:ref ref :commit (:commit retained) :base (:base retained) :tree (:tree retained)}))


(defn current-base
  "Resolve the server-selected repository's current commit. No branch mutation."
  [repository]
  (git-text repository "rev-parse" "--verify" "HEAD^{commit}"))
