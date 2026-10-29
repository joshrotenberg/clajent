(ns clajent.cli-worktree-test
  (:require [clajent.cli :as cli]
            [clajent.cli-support :refer [in-dir issues-repo!]]
            [clajent.cli.worktree :as worktree-cli]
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

(defn- commit! [cwd file]
  (write! cwd file file)
  (g cwd "add" file)
  (g cwd "commit" "-q" "-m" (str "add " file))
  (git/resolve-commit cwd "HEAD"))

(defn- pr-row [n state sha]
  {"number" n "state" state "isDraft" false "url" (str "https://github.com/o/r/pull/" n) "headRefOid" sha})

(deftest parse-args-and-errors
  (is (= [["x"] {:base "main" :force? true}] (worktree-cli/parse-args ["x" "--base" "main" "--force"])))
  (is (= [[] {:base "v1"}] (worktree-cli/parse-args ["--base=v1"])))
  (doseq [args [["--nope"] ["--base"] ["--force=yes"]]]
    (is (= :invalid-input (:kind (error-data #(worktree-cli/parse-args args)))) (pr-str args)))
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)]
        (doseq [args [["nope"] [] ["new"] ["new" "a" "b"] ["list" "x"] ["prune" "x"]]]
          (is (= :invalid-input (:kind (error-data #(worktree-cli/command repo args)))) (pr-str args)))
        (is (= :worktree-not-found (:kind (error-data #(worktree-cli/command repo ["path" "nope"])))))
        (is (str/includes? (with-out-str (in-dir repo #(cli/dispatch ["worktree" "--help"]))) "cj worktree prune"))))))

(deftest new-path-list-and-rm
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            wt #(str dir "/repo.worktrees/" %)
            cmd #(in-dir repo (fn [] (worktree-cli/command repo %)))]
        (testing "new makes a branch from HEAD or --base in the default root"
          (is (= {:path (wt "feat") :branch "feat" :created? true}
                 (select-keys (cmd ["new" "feat"]) [:path :branch :created?])))
          (commit! repo "b.txt")
          (is (= (git/resolve-commit repo "HEAD~1")
                 (:head (cmd ["new" "old" "--base" "HEAD~1"])))))
        (testing "path prints the path alone, found by branch, directory name or path"
          (is (= (str (wt "feat") "\n") (with-out-str (in-dir repo #(cli/dispatch ["worktree" "path" "feat"])))))
          (g repo "branch" "-m" "old" "renamed")
          (is (= (wt "old") (cmd ["path" "old"])) "by directory name under the default root")
          (is (= (wt "old") (cmd ["path" "../repo.worktrees/old"])) "by path relative to cwd"))
        (testing "list reports claims, dirty state and pull requests"
          (write! (wt "feat") "new.txt" "x")
          (g repo "worktree" "lock" "--reason" "moving disks" (wt "old"))
          (let [result (with-redefs [clajent.gh/pr-list (fn [{:keys [head]}]
                                                          (if (= "feat" head) [(pr-row 3 "OPEN" "x")] []))]
                         (cmd ["list"]))
                by-path (into {} (map (juxt :path identity) (:worktrees result)))]
            (is (= (str dir "/repo.worktrees") (:root result)))
            (is (= [repo (wt "feat") (wt "old")] (mapv :path (:worktrees result))))
            (is (not (contains? (by-path repo) :pr)) "the main checkout is not looked up")
            (is (= {:dirty? true :claimed? false :merged? false
                    :pr {:number 3 :state :open :draft? false :url "https://github.com/o/r/pull/3"}}
                   (select-keys (by-path (wt "feat")) [:dirty? :claimed? :merged? :pr])))
            (is (= {:branch "renamed" :pr nil :merged? false :claimed? true :owner {:reason "moving disks"}}
                   (select-keys (by-path (wt "old")) [:branch :pr :merged? :claimed? :owner]))))
          (g repo "worktree" "unlock" (wt "old")))
        (testing "list keeps going without gh and says so"
          (let [result (with-redefs [clajent.gh/pr-list (fn [_] (throw (ex-info "gh: not logged in" {:kind :command-failed})))]
                         (cmd ["list"]))]
            (is (= 3 (count (:worktrees result))))
            (is (not-any? #(contains? % :pr) (:worktrees result)))
            (is (str/includes? (first (:warnings result)) "not logged in"))))
        (testing "rm refuses a dirty worktree, and keeps the branch unless asked"
          (is (= :dirty-worktree (:kind (error-data #(cmd ["rm" "feat"])))))
          (is (= {:path (wt "feat") :branch "feat" :branch-deleted? false} (cmd ["rm" "feat" "--force"])))
          (is (worktree/branch-exists? repo "feat"))
          (let [r (cmd ["rm" "renamed" "--delete-branch"])]
            (is (true? (:branch-deleted? r)) "renamed is merged into HEAD, so -d deletes it"))
          (is (= [repo] (mapv :path (worktree/list repo)))))))))

(deftest prune-merged-covers-merge-commits-and-squash-merges
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            wt #(str dir "/repo.worktrees/" %)
            new! #(:path (worktree/create! repo {:branch %}))
            tips (atom {})
            asked (atom [])]
        (doseq [b ["merge-pr" "squash-pr" "later" "dirty-pr" "open-pr" "claimed-pr" "inside-pr"]]
          (new! b)
          (swap! tips assoc b (commit! (wt b) (str b ".txt"))))
        (testing "setup: a merge commit, a squash merge, and work after a merge"
          (g repo "merge" "-q" "--no-ff" "-m" "Merge merge-pr" "merge-pr")
          (g repo "merge" "-q" "--squash" "squash-pr")
          (g repo "commit" "-q" "-m" "squash-pr (#2)")
          (is (not= 0 (count (str/trim (g repo "rev-list" "HEAD..squash-pr")))) "squash-pr is not an ancestor of main")
          (commit! (wt "later") "after-merge.txt")
          (write! (wt "dirty-pr") "uncommitted.txt" "x")
          (g repo "worktree" "lock" "--reason"
             (let [parent (.get (.parent (java.lang.ProcessHandle/current)))
                   started (some-> (.orElse (.startInstant (.info parent)) nil) str)]
               (str "cj pid=" (.pid parent) (when started (str " started=" started)) " what=other session"))
             (wt "claimed-pr"))
          (g repo "branch" "loose-merged" (get @tips "merge-pr")))
        (let [prs (fn [head]
                    (case head
                      "merge-pr" [(pr-row 1 "MERGED" (get @tips "merge-pr"))]
                      "squash-pr" [(pr-row 2 "MERGED" (get @tips "squash-pr"))]
                      "later" [(pr-row 3 "MERGED" (get @tips "later"))]
                      "dirty-pr" [(pr-row 4 "MERGED" (get @tips "dirty-pr"))]
                      "claimed-pr" [(pr-row 5 "MERGED" (get @tips "claimed-pr"))]
                      "open-pr" [(pr-row 6 "OPEN" (get @tips "open-pr"))]
                      "loose-merged" [(pr-row 7 "MERGED" (get @tips "merge-pr"))]
                      "inside-pr" [(pr-row 8 "MERGED" (get @tips "inside-pr"))]
                      []))
              run (fn run
                    ([args] (run repo args))
                    ([cwd args]
                     (with-redefs [clajent.gh/pr-list (fn [{:keys [head state]}]
                                                        (swap! asked conj [head state])
                                                        (cond->> (prs head) (= "merged" state) (filterv #(= "MERGED" (get % "state")))))]
                       (in-dir cwd #(worktree-cli/command cwd args)))))]
          (testing "--dry-run lists what would go and changes nothing"
            (let [result (run ["prune" "--merged" "--dry-run"])]
              (is (true? (:dry-run? result)))
              (is (= [{:path (wt "inside-pr") :branch "inside-pr"} {:path (wt "merge-pr") :branch "merge-pr"}
                      {:path (wt "squash-pr") :branch "squash-pr"}]
                     (:removed result)))
              (is (= #{["claimed-pr" :claimed] ["dirty-pr" :dirty]} (set (map (juxt :branch :reason) (:kept result)))))
              (is (every? #(.isDirectory (io/file (wt %))) ["merge-pr" "squash-pr"]))
              (is (every? #(= "merged" (second %)) @asked))))
          (testing "run from inside a merged worktree, that worktree is kept and the others go; squash merges included"
            (let [result (run (wt "inside-pr") ["prune" "--merged"])]
              (is (= [{:path (wt "merge-pr") :branch "merge-pr" :branch-deleted? true}
                      {:path (wt "squash-pr") :branch "squash-pr" :branch-deleted? true}]
                     (:removed result)))
              (is (= #{["claimed-pr" :claimed] ["dirty-pr" :dirty] ["inside-pr" :current]}
                     (set (map (juxt :branch :reason) (:kept result))))))
            (is (not-any? #(worktree/branch-exists? repo %) ["merge-pr" "squash-pr"]))
            (is (not-any? #(.exists (io/file (wt %))) ["merge-pr" "squash-pr"])))
          (testing "dirty, claimed, open and later-committed worktrees and branches without a worktree are untouched"
            (is (= [repo (wt "claimed-pr") (wt "dirty-pr") (wt "inside-pr") (wt "later") (wt "open-pr")]
                   (mapv :path (worktree/list repo))))
            (is (.exists (io/file (wt "dirty-pr") "uncommitted.txt")))
            (is (every? #(worktree/branch-exists? repo %)
                        ["later" "dirty-pr" "open-pr" "claimed-pr" "inside-pr" "loose-merged" "main"])))
          (testing "prune alone drops only worktrees whose directory is gone"
            (run! #(io/delete-file %) (reverse (file-seq (io/file (wt "open-pr")))))
            (reset! asked [])
            (is (= {:pruned [(wt "open-pr")]} (run ["prune"])))
            (is (empty? @asked))))))))

(deftest cj-skills-carry-the-worktree-guidance
  (doseq [path ["skills/cj/SKILL.md" "plugin/cj/skills/cj/SKILL.md"]]
    (let [text (slurp path)]
      (is (str/includes? text "Never switch branches in a checkout another session may be using") path)
      (is (str/includes? text "cj worktree new NAME") path)
      (is (str/includes? text "cj worktree prune --merged") path))))
