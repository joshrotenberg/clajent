(ns clajent.worktree-test
  (:require [clajent.cli-support :refer [issues-repo!]]
            [clajent.gh]
            [clajent.git :as git]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clajent.worktree :as worktree]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- g [cwd & args]
  (apply git/git cwd "-c" "user.email=t@example.invalid" "-c" "user.name=T"
         "-c" "commit.gpgSign=false" "-c" "core.hooksPath=/dev/null" args))

(defn- parent-claim
  "A cj claim naming this test process's parent: live with its own start
  instant, stale with another."
  ([what] (parent-claim what nil))
  ([what started]
   (let [parent (.get (.parent (java.lang.ProcessHandle/current)))
         started (or started (some-> (.orElse (.startInstant (.info parent)) nil) str))]
     (str "cj pid=" (.pid parent) (when started (str " started=" started)) " what=" what))))

(def ^:private me (.pid (java.lang.ProcessHandle/current)))

(deftest parse-list-reads-porcelain
  (is (= [{:path "/r" :head "a" :branch "main"}
          {:path "/r.worktrees/b" :head "b" :branch "feat/b" :lock "cj pid=1 what=x y"}
          {:path "/d" :head "c" :detached? true :lock ""}
          {:path "/gone" :head "d" :branch "g" :prunable? true}]
         (worktree/parse-list (str "worktree /r\u0000HEAD a\u0000branch refs/heads/main\u0000\u0000"
                                   "worktree /r.worktrees/b\u0000HEAD b\u0000branch refs/heads/feat/b\u0000locked cj pid=1 what=x y\u0000\u0000"
                                   "worktree /d\u0000HEAD c\u0000detached\u0000locked\u0000\u0000"
                                   "worktree /gone\u0000HEAD d\u0000branch refs/heads/g\u0000prunable gitdir file points to non-existent location\u0000\u0000"))))
  (is (= [] (worktree/parse-list ""))))

(deftest owner-reads-claims
  (is (= {:pid me :what "work-issue 17" :live? true}
         (worktree/owner (str "cj pid=" me " what=work-issue 17"))))
  (is (false? (:live? (worktree/owner (str "cj pid=" me " started=2000-01-01T00:00:00Z what=x"))))
      "a reused pid with another start instant is not the owner")
  (is (= {:reason "moving disks"} (worktree/owner "moving disks"))))

(deftest create-list-and-find
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            wt (str dir "/repo.worktrees/feat")]
        (is (= (str dir "/repo.worktrees") (worktree/default-root repo)))
        (testing "a new branch from HEAD at the default path"
          (let [entry (worktree/create! repo {:branch "feat"})]
            (is (= {:path wt :branch "feat" :head (git/resolve-commit repo "HEAD") :main? false
                    :claimed? false :dirty? false :created? true}
                   entry))))
        (testing "an existing branch is checked out as it is, and a base for it is refused"
          (g repo "branch" "loose" "HEAD")
          (is (= "loose" (:branch (worktree/create! repo {:branch "loose"}))))
          (g repo "branch" "other")
          (is (= :already-exists (:kind (error-data #(worktree/create! repo {:branch "other" :base "HEAD"}))))))
        (testing "an existing path, a branch checked out elsewhere, and bad names are refused"
          (is (= :already-exists (:kind (error-data #(worktree/create! repo {:branch "x" :path wt})))))
          (is (= {:kind :already-exists :branch "feat" :path wt}
                 (error-data #(worktree/create! repo {:branch "feat" :path (str dir "/elsewhere")}))))
          (is (= :invalid-input (:kind (error-data #(worktree/create! repo {:branch "-x"})))))
          (is (= :invalid-input (:kind (error-data #(worktree/create! repo {:branch "a..b"})))))
          (is (= :invalid-input (:kind (error-data #(worktree/create! repo {:branch "y" :path "relative"}))))))
        (testing "list reports every worktree, the main checkout first, with dirty state"
          (write! wt "new.txt" "x")
          (let [entries (worktree/list wt)]
            (is (= [repo wt (str dir "/repo.worktrees/loose")] (mapv :path entries)))
            (is (= [true false false] (mapv :main? entries)))
            (is (= [false true false] (mapv :dirty? entries)))))
        (testing "find by branch or path, from any worktree"
          (is (= wt (:path (worktree/find repo {:branch "feat"}))))
          (is (= "feat" (:branch (worktree/find (str dir "/repo.worktrees/loose") {:path wt}))))
          (is (nil? (worktree/find repo {:branch "nope"})))
          (is (nil? (worktree/find repo {:path dir}))))
        (testing "upstream, ahead and behind when the branch tracks one"
          (g repo "branch" "--set-upstream-to=main" "loose")
          (g repo "commit" "-q" "--allow-empty" "-m" "ahead of loose")
          (is (= {:upstream "main" :ahead 0 :behind 1}
                 (select-keys (worktree/find repo {:branch "loose"}) [:upstream :ahead :behind]))))))))

(deftest claim-and-release
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            wt (:path (worktree/create! repo {:branch "feat"}))]
        (testing "a claim locks the worktree with this process's pid, start instant and purpose"
          (let [entry (worktree/claim! repo wt {:what "work-issue 17\nsecond line"})]
            (is (:claimed? entry))
            (is (= {:pid me :what "work-issue 17 second line" :live? true} (dissoc (:owner entry) :started)))
            (is (str/includes? (git/git repo "worktree" "list" "--porcelain") (str "locked cj pid=" me)))))
        (testing "a held claim is refused, naming the owner, even to this process"
          (let [data (error-data #(worktree/claim! repo wt {:what "again"}))]
            (is (= :worktree-claimed (:kind data)))
            (is (= "work-issue 17 second line" (get-in data [:owner :what])))))
        (testing "release removes only this process's claim"
          (is (true? (worktree/release! repo wt)))
          (is (false? (worktree/release! repo wt)))
          (is (nil? (:owner (worktree/find repo {:path wt}))))
          (g repo "worktree" "lock" "--reason" (parent-claim "other session") wt)
          (is (false? (worktree/release! repo wt)))
          (is (= "other session" (get-in (worktree/find repo {:path wt}) [:owner :what])))
          (is (true? (:claimed? (worktree/find repo {:path wt})))))
        (testing "a live claim is taken over only with :force?"
          (is (= :worktree-claimed (:kind (error-data #(worktree/claim! repo wt {:what "mine"})))))
          (is (= me (get-in (worktree/claim! repo wt {:what "mine" :force? true}) [:owner :pid])))
          (worktree/release! repo wt))
        (testing "a stale claim from a dead owner is reported and taken over"
          (g repo "worktree" "lock" "--reason" (parent-claim "crashed" "2000-01-01T00:00:00Z") wt)
          (let [entry (worktree/find repo {:path wt})]
            (is (false? (:claimed? entry)))
            (is (= {:what "crashed" :live? false :started "2000-01-01T00:00:00Z"}
                   (select-keys (:owner entry) [:what :live? :started]))))
          (is (= {:pid me :what "take over"} (select-keys (:owner (worktree/claim! repo wt {:what "take over"})) [:pid :what])))
          (worktree/release! repo wt))
        (testing "a lock cj did not write counts as claimed"
          (g repo "worktree" "lock" "--reason" "moving disks" wt)
          (let [data (error-data #(worktree/claim! repo wt {:what "x"}))]
            (is (= {:kind :worktree-claimed :owner {:reason "moving disks"}} (select-keys data [:kind :owner]))))
          (g repo "worktree" "unlock" wt))
        (testing "the main checkout, which git cannot lock, is claimed through a file in the git directory"
          (let [entry (worktree/claim! repo repo {:what "work-issue --here"})]
            (is (:main? entry))
            (is (= "work-issue --here" (get-in entry [:owner :what])))
            (is (.isFile (io/file repo ".git" "cj-claim")))
            (is (= :worktree-claimed (:kind (error-data #(worktree/claim! repo repo {:what "x"})))))
            (is (true? (worktree/release! repo repo)))
            (is (not (.exists (io/file repo ".git" "cj-claim"))))
            (spit (io/file repo ".git" "cj-claim") (parent-claim "dead" "2000-01-01T00:00:00Z"))
            (is (false? (:claimed? (worktree/find repo {:path repo}))))
            (is (= me (get-in (worktree/claim! repo repo {:what "y"}) [:owner :pid])))
            (worktree/release! repo repo)))
        (testing "a path that is no worktree of the repository"
          (is (= :worktree-not-found (:kind (error-data #(worktree/claim! repo dir {:what "x"}))))))))))

(deftest remove-refuses-dirty-or-claimed-worktrees
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            wt (:path (worktree/create! repo {:branch "feat"}))]
        (testing "a dirty worktree"
          (write! wt "new.txt" "x")
          (is (= :dirty-worktree (:kind (error-data #(worktree/remove! repo wt {})))))
          (io/delete-file (io/file wt "new.txt")))
        (testing "a claimed worktree"
          (g repo "worktree" "lock" "--reason" (parent-claim "other session") wt)
          (let [data (error-data #(worktree/remove! repo wt {}))]
            (is (= :worktree-claimed (:kind data)))
            (is (= "other session" (get-in data [:owner :what]))))
          (is (.isDirectory (io/file wt))))
        (testing "the main checkout"
          (is (= :invalid-input (:kind (error-data #(worktree/remove! repo repo {:force? true}))))))
        (testing "a stale claim does not block removal; the branch is kept unless asked"
          (g repo "worktree" "unlock" wt)
          (g repo "worktree" "lock" "--reason" (parent-claim "crashed" "2000-01-01T00:00:00Z") wt)
          (is (= {:path wt :branch "feat" :branch-deleted? false} (worktree/remove! repo wt {})))
          (is (not (.exists (io/file wt))))
          (is (worktree/branch-exists? repo "feat")))
        (testing ":delete-branch :merged refuses an unmerged branch; :force deletes it"
          (let [wt (:path (worktree/create! repo {:branch "work"}))]
            (g wt "commit" "-q" "--allow-empty" "-m" "unmerged")
            (let [r (worktree/remove! repo wt {:delete-branch :merged})]
              (is (false? (:branch-deleted? r)))
              (is (str/includes? (:branch-error r) "not fully merged"))
              (is (worktree/branch-exists? repo "work"))))
          (let [wt (:path (worktree/create! repo {:branch "work"}))]
            (is (true? (:branch-deleted? (worktree/remove! repo wt {:delete-branch :force}))))
            (is (not (worktree/branch-exists? repo "work")))))
        (testing ":force? removes a dirty, claimed worktree"
          (let [wt (:path (worktree/create! repo {:branch "scratch"}))]
            (write! wt "new.txt" "x")
            (g repo "worktree" "lock" "--reason" (parent-claim "other") wt)
            (worktree/remove! repo wt {:force? true})
            (is (not (.exists (io/file wt))))))))))

(deftest prune-drops-missing-worktrees-and-merged-ones
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            gone (:path (worktree/create! repo {:branch "gone"}))
            merged (:path (worktree/create! repo {:branch "merged"}))
            dirty (:path (worktree/create! repo {:branch "dirty"}))
            claimed (:path (worktree/create! repo {:branch "claimed"}))
            _ (g repo "branch" "loose")
            _ (g repo "branch" "kept")]
        (write! dirty "new.txt" "x")
        (g repo "worktree" "lock" "--reason" (parent-claim "other session") claimed)
        (testing "without :merged? only worktrees whose directory is gone"
          (run! #(io/delete-file %) (reverse (file-seq (io/file gone))))
          (is (= {:pruned [gone]} (worktree/prune! repo)))
          (is (nil? (worktree/find repo {:path gone}))))
        (let [merged? #(contains? #{"merged" "dirty" "claimed" "loose" "main"} (:branch %))]
          (testing ":dry-run? reports without changing anything"
            (is (= {:pruned [] :removed [{:path merged :branch "merged"} {:branch "loose"}]
                    :kept [{:path claimed :branch "claimed" :reason :claimed
                            :owner (:owner (worktree/find repo {:path claimed}))}
                           {:path dirty :branch "dirty" :reason :dirty}]}
                   (update (worktree/prune! repo {:merged? merged? :dry-run? true}) :kept #(sort-by :path %))))
            (is (.isDirectory (io/file merged))))
          (testing "merged worktrees and branches go; dirty, claimed, unmerged and checked-out ones stay"
            (let [result (worktree/prune! repo {:merged? merged?})]
              (is (= [{:path merged :branch "merged" :branch-deleted? true} {:branch "loose" :branch-deleted? true}]
                     (:removed result)))
              (is (= #{:dirty :claimed} (set (map :reason (:kept result))))))
            (is (not (.exists (io/file merged))))
            (is (not-any? #(worktree/branch-exists? repo %) ["merged" "loose"]))
            (is (every? #(worktree/branch-exists? repo %) ["dirty" "claimed" "kept" "main"]))
            (is (.isDirectory (io/file dirty)))
            (is (.isDirectory (io/file claimed)))))))))

(deftest with-worktree-claims-for-the-call
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            seen (atom nil)]
        (testing "creates, claims, runs, releases and keeps"
          (is (= :done (worktree/with-worktree repo {:branch "feat" :what "job"}
                         (fn [entry] (reset! seen entry)
                           (is (:claimed? (worktree/find repo {:path (:path entry)})))
                           :done))))
          (is (= {:branch "feat" :created? true :claimed? true} (select-keys @seen [:branch :created? :claimed?])))
          (is (false? (:claimed? (worktree/find repo {:branch "feat"})))))
        (testing "reuses a worktree, and releases when f throws"
          (is (= "boom" (ex-message (try (worktree/with-worktree repo {:branch "feat" :what "job"}
                                           (fn [entry] (reset! seen entry) (throw (ex-info "boom" {}))))
                                         (catch Exception e e)))))
          (is (false? (:created? @seen)))
          (is (false? (:claimed? (worktree/find repo {:branch "feat"})))))
        (testing ":keep? false removes a clean worktree and keeps a dirty one"
          (worktree/with-worktree repo {:branch "scratch" :what "job" :keep? false} identity)
          (is (nil? (worktree/find repo {:branch "scratch"})))
          (worktree/with-worktree repo {:branch "dirty" :what "job" :keep? false} #(write! (:path %) "x.txt" "x"))
          (is (:dirty? (worktree/find repo {:branch "dirty"}))))
        (testing "a :path alone must be a worktree, and a claimed one is refused"
          (is (= :worktree-not-found (:kind (error-data #(worktree/with-worktree repo {:path dir :what "x"} identity)))))
          (let [wt (:path (worktree/find repo {:branch "feat"}))]
            (g repo "worktree" "lock" "--reason" (parent-claim "other session") wt)
            (is (= :worktree-claimed (:kind (error-data #(worktree/with-worktree repo {:path wt :what "x"} identity)))))))))))

(deftest prepare-makes-a-kickoff-commit-pushes-and-opens-a-draft
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            remote (str dir "/remote.git")
            calls (atom [])]
        (git/git dir "init" "-q" "--bare" remote)
        (git/git repo "remote" "add" "origin" remote)
        ;; prepare! commits with the repository's own configuration.
        (doseq [[k v] {"user.email" "t@example.invalid" "user.name" "T" "commit.gpgSign" "false" "core.hooksPath" "/dev/null"}]
          (git/git repo "config" k v))
        (let [result (with-redefs [clajent.gh/run (fn [args opts]
                                                    (swap! calls conj [args (:cwd opts)])
                                                    {:exit 0 :out "Creating draft pull request\nhttps://github.com/o/r/pull/42\n"})]
                       (worktree/prepare! repo {:branch "issue-7-fix" :title "Fix it" :body "## Summary\n\nPlan.\n"
                                                :message "chore: start work on #7" :repo "o/r"
                                                :gh {:env {"GH_X" "1"}}}))
              wt (str dir "/repo.worktrees/issue-7-fix")]
          (is (= {:path wt :branch "issue-7-fix" :base (git/resolve-commit repo "HEAD") :remote "origin"
                  :pr {:number 42 :url "https://github.com/o/r/pull/42"}}
                 (dissoc result :kickoff)))
          (testing "the kickoff commit is empty and on the remote with the branch tracking it"
            (is (= (:kickoff result) (git/resolve-commit wt "HEAD")))
            (is (= "chore: start work on #7" (:subject (first (git/log wt {:n 1})))))
            (is (= [] (git/diff-stat wt (:base result))))
            (is (= (:kickoff result) (git/resolve-commit remote "refs/heads/issue-7-fix")))
            (is (= "origin/issue-7-fix" (str/trim (git/git wt "rev-parse" "--abbrev-ref" "@{upstream}")))))
          (is (= [[["pr" "create" "--draft" "--head" "issue-7-fix" "--title" "Fix it" "--body" "## Summary\n\nPlan.\n"
                    "--repo" "o/r"] wt]]
                 @calls)))
        (testing "a failure after the worktree exists says what was made"
          (let [data (with-redefs [clajent.gh/run (fn [_ _] (throw (ex-info "gh failed" {:kind :command-failed})))]
                       (error-data #(worktree/prepare! repo {:branch "issue-8-fix" :title "T" :body ""})))]
            (is (= :command-failed (:kind data)))
            (is (= {:path (str dir "/repo.worktrees/issue-8-fix") :branch "issue-8-fix" :pushed? true}
                   (dissoc (:created data) :kickoff)))))))))
