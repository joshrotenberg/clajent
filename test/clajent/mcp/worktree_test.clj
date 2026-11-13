(ns clajent.mcp.worktree-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clajent.mcp.engine :as e]
            [clajent.mcp.recipe :as recipe]
            [clajent.mcp.store :as store]
            [clajent.core]
            [clajent.internal.worktree]))

(def fake (.getCanonicalPath (io/file "test/fixtures/fake-claude")))

(defn- sh [dir & args]
  (let [p (.start (doto (ProcessBuilder. ^java.util.List (vec args)) (.directory (io/file dir)) (.redirectErrorStream true)))
        out (slurp (.getInputStream p))]
    (when-not (zero? (.waitFor p)) (throw (ex-info (str args " failed: " out) {})))
    out))

(defn- repo
  "A new repository with one commit, as a canonical path, inside a fresh
  parent directory (worktrees go beside it)."
  []
  (let [parent (.toFile (java.nio.file.Files/createTempDirectory "wt" (make-array java.nio.file.attribute.FileAttribute 0)))
        dir (io/file parent "proj")]
    (.mkdirs dir)
    (sh dir "git" "init" "-q" "-b" "main")
    (sh dir "git" "config" "user.name" "Test")
    (sh dir "git" "config" "user.email" "test@example.com")
    (spit (io/file dir "README") "hi\n")
    (sh dir "git" "add" "-A")
    (sh dir "git" "commit" "-qm" "first")
    (.getCanonicalPath dir)))

(defn- eng [& [opts]]
  (e/engine (merge {:execution-options {:binary fake}} opts)))

(defn- done [g snap] (first (:runs (e/wait g [(:run snap)] {:timeout-ms 15000}))))

(def schema {"type" "object"
             "properties" {"summary" {"type" "string"} "commit_message" {"type" "string"}}
             "required" ["summary" "commit_message"]})

(deftest a-run-in-a-worktree-is-committed-when-it-succeeds
  (let [dir (repo)
        g (eng)
        snap (done g (e/spawn g {:provider "claude" :cwd dir :prompt "write a.txt message: feat: add a"
                                 :worktree {:branch "feat/a"} :output-schema schema}))
        {:keys [path branch base commit commits dirty]} (:worktree snap)]
    (is (= "succeeded" (:outcome snap)))
    (is (= (str (.getParent (io/file dir)) "/proj.worktrees/feat-a") path) "beside the main checkout, / as -")
    (is (= ["feat/a" "HEAD" false] [branch base dirty]))
    (is (= [commit] (mapv :sha commits)))
    (is (= "feat: add a" (:subject (first commits))) "the structured commit_message")
    (is (= "feat: add a" (str/trim (sh path "git" "log" "-1" "--format=%B"))))
    (is (= "Test\n" (sh path "git" "log" "-1" "--format=%an")) "as the repository's user")
    (is (str/blank? (sh dir "git" "status" "--porcelain")) "the main checkout is untouched")
    (testing "a follow-up runs in the same worktree and adds a commit"
      (let [again (done g (e/follow-up g (:session snap) {:prompt "write b.txt"}))]
        (is (= path (get-in again [:worktree :path])))
        (is (= 2 (count (get-in again [:worktree :commits]))))
        (is (= "agent: feat/a" (get-in again [:worktree :commits 0 :subject]))
            "data without commit_message, so the default message; newest first")
        (is (.exists (io/file path "b.txt")))))
    (testing "a run that changes nothing commits nothing"
      (let [quiet (done g (e/follow-up g (:session snap) {:prompt "just look"}))]
        (is (nil? (get-in quiet [:worktree :commit])))
        (is (= 2 (count (get-in quiet [:worktree :commits]))))))))

(deftest the-default-branch-and-message
  (let [dir (repo)
        g (eng)
        snap (done g (e/spawn g {:provider "claude" :cwd dir :prompt "write x.txt" :worktree true}))
        branch (str "agent/" (:session snap))]
    (is (= branch (get-in snap [:worktree :branch])))
    (is (= (str "agent: " branch) (get-in snap [:worktree :commits 0 :subject])) "no output schema")))

(deftest a-failed-run-leaves-its-changes-uncommitted
  (let [dir (repo)
        g (eng)
        snap (done g (e/spawn g {:provider "claude" :cwd dir :prompt "write x.txt then fail" :worktree true}))]
    (is (= "failed" (:outcome snap)))
    (is (nil? (get-in snap [:worktree :commit])))
    (is (= [] (get-in snap [:worktree :commits])))
    (is (true? (get-in snap [:worktree :dirty])))))

(deftest worktree-refusals
  (let [dir (repo)
        g (eng {:profiles {:impl {:provider :claude :worktree true}}})]
    (sh dir "git" "branch" "taken")
    (is (thrown-with-msg? Exception #"already exists"
                          (e/spawn g {:provider "claude" :cwd dir :prompt "x" :worktree {:branch "taken"}})))
    (is (thrown-with-msg? Exception #"not a valid branch name"
                          (e/spawn g {:provider "claude" :cwd dir :prompt "x" :worktree {:branch "a..b"}})))
    (is (thrown-with-msg? Exception #"is not a commit"
                          (e/spawn g {:provider "claude" :cwd dir :prompt "x" :worktree {:base "nope"}})))
    (is (thrown-with-msg? Exception #"git repository"
                          (e/spawn g {:provider "claude" :cwd (.getParent (io/file dir)) :prompt "x" :worktree true})))
    (is (thrown-with-msg? Exception #"must be true, false, or a map"
                          (e/spawn g {:provider "claude" :cwd dir :prompt "x" :worktree {:path "/tmp"}})))
    (is (thrown-with-msg? Exception #"cannot turn that off"
                          (e/spawn g {:profile "impl" :cwd dir :prompt "x" :worktree false})))
    (is (thrown-with-msg? Exception #"cannot run in a worktree"
                          (e/spawn g {:profile "impl" :cwd dir :prompt "x" :affinity "lane"})))
    (testing "the profile's worktree applies, and the explicit branch merges into it"
      (let [snap (done g (e/spawn g {:profile "impl" :cwd dir :prompt "write y" :worktree {:branch "from-call"}}))]
        (is (= "from-call" (get-in snap [:worktree :branch])))))))

(deftest a-worktree-session-is-followed-up-from-another-engine
  (let [dir (repo)
        s (store/memory)
        a (eng {:store s :roots [dir]})
        b (eng {:store s :roots [dir]})
        snap (done a (e/spawn a {:provider "claude" :cwd dir :prompt "write a" :worktree true}))
        again (done b (e/follow-up b (:session snap) {:prompt "write b"}))]
    (is (= (get-in snap [:worktree :path]) (get-in again [:worktree :path]))
        "the worktree is outside the roots; its repository is checked")
    (is (= 2 (count (get-in again [:worktree :commits]))))
    (is (= (:worktree snap) (:worktree (e/inspect b (:run snap)))) "the stored snapshot has it")))

(deftest a-worktree-recipe-takes-branch-and-base
  (let [r {:profile :impl :worktree true :args {:task {:desc "what" :require true}} :prompt "Do {{task}}."}]
    (is (= [:spawn {:prompt "Do it." :cwd "/p" :profile "impl" :worktree {:branch "b" :base "main"}}]
           (recipe/resolve-call r {:task "it" :branch "b" :base "main"} "/p")))
    (is (= {} (:worktree (second (recipe/resolve-call r {:task "it"} "/p")))))
    (is (thrown-with-msg? Exception #"branch" (recipe/resolve-call r {:task "it" :session "s" :branch "b"} "/p")))
    (is (thrown-with-msg? Exception #"unknown arguments: branch"
                          (recipe/resolve-call (dissoc r :worktree) {:task "it" :branch "b"} "/p")))))

(deftest spawn-over-mcp-keeps-the-schema-as-given
  (let [dir (repo)
        g (eng)
        spawn (some #(when (= "spawn" (:name %)) %) ((requiring-resolve 'clajent.mcp/tools) g))
        props (get-in spawn [:input-schema :properties])]
    (is (contains? props :worktree))
    (is (contains? props :output_schema))
    ((:handler spawn) {"provider" "claude" "cwd" dir "prompt" "write m.txt message: fix: m"
                       "worktree" {"branch" "m"} "output_schema" schema} {})
    (let [snap (done g {:run (first (keys (:runs @g)))})]
      (is (= "fix: m" (get-in snap [:worktree :commits 0 :subject]))
          "commit_message reached the CLI's schema unrenamed"))))

(deftest attribution-stays-out-of-the-commit-message
  (let [message (fn [m] (#'e/commit-message {:data {"commit_message" m}} "feat/a"))]
    (is (= "feat: a\n\nThe body." (message "feat: a\n\nThe body.\n\nCo-Authored-By: Claude <noreply@anthropic.com>\n")))
    (is (= "feat: a" (message "feat: a\n\nco-authored-by: x\n\n🤖 Generated with [Claude Code](https://claude.com/claude-code)")))
    (is (= "agent: feat/a" (message "Co-Authored-By: x")) "nothing left, so the default")
    (is (= "fix: Generated with care" (message "fix: Generated with care")) "only whole attribution lines")))

(deftest a-run-reporting-failed-checks-is-not-committed
  (let [dir (repo)
        g (eng)
        snap (done g (e/spawn g {:provider "claude" :cwd dir :prompt "write a.txt red checks message: feat: a"
                                 :worktree {:branch "feat/a"} :output-schema schema}))
        {:keys [path commit commits dirty not-committed]} (:worktree snap)]
    (is (= "succeeded" (:outcome snap)) "the run finished; its work was not committed")
    (is (nil? commit))
    (is (= [] commits))
    (is (true? dirty))
    (is (str/includes? not-committed "checks did not pass"))
    (is (.exists (io/file path "a.txt")) "its changes stay in the worktree")
    (testing "a follow-up that does not report a failure commits them"
      (let [again (done g (e/follow-up g (:session snap) {:prompt "write b.txt message: feat: a and b"
                                                          :output-schema schema}))]
        (is (nil? (get-in again [:worktree :not-committed])))
        (is (= ["feat: a and b"] (mapv :subject (get-in again [:worktree :commits]))))
        (is (false? (get-in again [:worktree :dirty])))))))

(defn- run-cli
  "Runs recipe/run! for a worktree recipe in a bb subprocess, as a
  bb task does, against the fake provider in dir: {:exit :out :err}. A
  subprocess because run! exits nonzero when the work is not committed."
  [dir task]
  (let [form (pr-str
              `(do (require 'clajent.mcp.engine 'clajent.mcp.recipe)
                   (clajent.mcp.recipe/run!
                    (clajent.mcp.engine/engine {:execution-options {:binary ~fake}
                                                :profiles {:impl {:provider :claude :worktree true
                                                                  :output-schema ~schema}}})
                    {:profile :impl :worktree true :args {:task {:desc "what" :require true}} :prompt "{{task}}"}
                    ["--task" ~task "--branch" "feat/cli"]
                    {:name "implement" :project ~dir})
                   (System/exit 0)))
        p (.start (doto (ProcessBuilder. ^java.util.List ["bb" "-cp" (.getCanonicalPath (io/file "src")) "-e" form])
                    (.directory (io/file dir))))
        out (future (slurp (.getInputStream p)))
        err (future (slurp (.getErrorStream p)))]
    {:exit (.waitFor p) :out @out :err @err}))

(deftest implement-exits-nonzero-when-its-work-is-not-committed
  (testing "checks reported as failing: exit 1, the change left uncommitted"
    (let [dir (repo)
          {:keys [exit err]} (run-cli dir "write a.txt red checks message: feat: a")
          path (str (.getParent (io/file dir)) "/proj.worktrees/feat-cli")]
      (is (= 1 exit))
      (is (str/includes? err "nothing committed: the run reported that its checks did not pass") err)
      (is (str/includes? err "uncommitted changes remain"))
      (is (.exists (io/file path "a.txt")))
      (is (= "first" (str/trim (sh path "git" "log" "-1" "--format=%s"))) "no commit on the branch")))
  (testing "a passing run: exit 0 and a commit"
    (let [dir (repo)
          {:keys [exit err]} (run-cli dir "write a.txt message: feat: a")
          path (str (.getParent (io/file dir)) "/proj.worktrees/feat-cli")]
      (is (= 0 exit) err)
      (is (str/includes? err ", committed "))
      (is (= "feat: a" (str/trim (sh path "git" "log" "-1" "--format=%s")))))))

(deftest a-saved-sessions-worktree-must-be-a-worktree-of-its-repository
  (let [dir (repo)
        other (repo)
        g (eng {:roots [dir]})
        snap (done g (e/spawn g {:provider "claude" :cwd dir :prompt "write a.txt" :worktree {:branch "exp/s"}}))
        saved (:saved-session snap)]
    (spit (io/file other "loose.txt") "x")
    (testing "a path that is another repository is refused, and nothing is committed there"
      (let [bad (assoc-in saved [:config :worktree :path] other)]
        (is (thrown-with-msg? Exception #"is not a worktree of"
                              (e/follow-up g bad {:prompt "write b.txt"})))
        (is (= "first" (str/trim (sh other "git" "log" "-1" "--format=%s"))))
        (is (str/includes? (sh other "git" "status" "--porcelain") "loose.txt"))))
    (testing "the main checkout, and a branch that is not the one checked out, are refused"
      (is (thrown-with-msg? Exception #"is not a worktree of"
                            (e/follow-up g (assoc-in saved [:config :worktree :path] dir) {:prompt "x"})))
      (is (thrown-with-msg? Exception #"is not a worktree of"
                            (e/follow-up g (assoc-in saved [:config :worktree :branch] "main") {:prompt "x"}))))
    (testing "the descriptor a worktree run saved is accepted"
      (let [again (done g (e/follow-up g saved {:prompt "write c.txt"}))]
        (is (= "succeeded" (:outcome again)))
        (is (= 2 (count (get-in again [:worktree :commits]))))))))

(deftest a-spawn-that-fails-after-its-worktree-is-made-leaves-nothing
  (let [dir (repo)
        s (store/memory)
        g (eng {:store s})
        path (str dir ".worktrees/exp-d")
        bad {:provider "claude" :prompt "write a.txt" :cwd dir :worktree {:branch "exp/d"}}]
    (is (thrown-with-msg? Exception #"Unknown or unsupported option keys"
                          (e/spawn g (assoc bad :native-options {:bogus-option 1}))))
    (is (str/blank? (sh dir "git" "branch" "--list" "exp/d")))
    (is (not (.exists (io/file path))))
    (is (nil? (store/session s "session-1")) "no session row")
    (is (= "succeeded" (:outcome (done g (e/spawn g bad)))) "the same spawn without the bad option")))

(defn- refuse-commits! [dir]
  (let [hook (io/file dir ".git" "hooks" "pre-commit")]
    (.mkdirs (.getParentFile hook))
    (spit hook "#!/bin/sh\necho 'hook says no' >&2\nexit 1\n")
    (.setExecutable hook true)
    (sh dir "git" "config" "core.hooksPath" (str (.getParentFile hook)))))

(deftest a-commit-git-refuses-is-reported-as-not-committed
  (let [dir (repo)
        g (eng)]
    (refuse-commits! dir)
    (let [snap (done g (e/spawn g {:provider "claude" :cwd dir :prompt "write a.txt" :worktree {:branch "exp/f"}}))
          {:keys [commit not-committed error]} (:worktree snap)]
      (is (= "succeeded" (:outcome snap)))
      (is (nil? commit))
      (is (some? error))
      (is (str/includes? not-committed "hook says no") not-committed))
    (testing "implement exits 1"
      (let [dir (repo)
            _ (refuse-commits! dir)
            {:keys [exit err]} (run-cli dir "write a.txt")]
        (is (= 1 exit))
        (is (str/includes? err "hook says no") err)))))

(defn- hook! [dir name body]
  (let [hook (io/file dir ".git" "hooks" name)]
    (.mkdirs (.getParentFile hook))
    (spit hook (str "#!/bin/sh\n" body "\n"))
    (.setExecutable hook true)
    (sh dir "git" "config" "core.hooksPath" (str (.getParentFile hook)))))

(defn- rm-rf [f] (run! #(.delete ^java.io.File %) (reverse (file-seq (io/file f)))))

(deftest a-stale-registration-over-another-repository-is-refused
  (let [dir (repo)
        g (eng {:roots [dir]})
        snap (done g (e/spawn g {:provider "claude" :cwd dir :prompt "write a.txt" :worktree {:branch "exp/r"}}))
        saved (:saved-session snap)
        path (get-in saved [:config :worktree :path])]
    (rm-rf path)
    (.mkdirs (io/file path))
    (sh path "git" "init" "-q" "-b" "main")
    (is (thrown-with-msg? Exception #"is not a worktree of"
                          (e/follow-up g saved {:prompt "write b.txt"})))))

(deftest settling-is-bounded-when-a-hook-keeps-a-pipe-open
  (let [dir (repo)
        wt (#'clajent.internal.worktree/create! {:cwd dir :branch "exp/p"})]
    (hook! dir "pre-commit" "sleep 30 &\nexit 0")
    (spit (io/file (:path wt) "a.txt") "x")
    (let [t0 (System/currentTimeMillis)
          settled (with-redefs [clajent.internal.worktree/settle-timeout-ms 2000]
                    (clajent.internal.worktree/settle! wt true "m"))]
      (is (< (- (System/currentTimeMillis) t0) 10000))
      (is (some? (:commit settled))))))

(deftest a-failing-hook-in-worktree-add-leaves-nothing
  (let [dir (repo)
        g (eng)
        path (str dir ".worktrees/exp-h")]
    (hook! dir "post-checkout" "exit 1")
    (is (thrown? Exception (e/spawn g {:provider "claude" :cwd dir :prompt "x" :worktree {:branch "exp/h"}})))
    (is (str/blank? (sh dir "git" "branch" "--list" "exp/h")))
    (is (not (.exists (io/file path))))))

(deftest a-directory-of-another-branchs-worktree-is-left-alone
  (let [dir (repo)
        g (eng)
        wt (#'clajent.internal.worktree/create! {:cwd dir :branch "feature-x"})]
    (is (thrown? Exception (e/spawn g {:provider "claude" :cwd dir :prompt "x" :worktree {:branch "feature/x"}})))
    (is (.exists (io/file (:path wt))) "feature-x's worktree is untouched")
    (is (str/includes? (sh dir "git" "branch" "--list" "feature-x") "feature-x"))
    (is (str/blank? (sh dir "git" "branch" "--list" "feature/x")))))

(defn- store-failing-put-run
  "A memory store whose put-run! throws. A store, not with-redefs: on the JVM
  a reify's protocol methods are called through its interface, not the var."
  []
  (let [m (store/memory)]
    (reify store/Store
      (next-id! [_ kind] (store/next-id! m kind))
      (put-session! [_ x] (store/put-session! m x))
      (delete-session! [_ sid] (store/delete-session! m sid))
      (session [_ sid] (store/session m sid))
      (claim-session! [_ sid owner stale?] (store/claim-session! m sid owner stale?))
      (release-session! [_ sid owner] (store/release-session! m sid owner))
      (put-starting! [_ r t] (store/put-starting! m r t))
      (claim-launch! [_ rid token owner] (store/claim-launch! m rid token owner))
      (expire-launch! [_ rid snap] (store/expire-launch! m rid snap))
      (fail-launch! [_ rid owner snap] (store/fail-launch! m rid owner snap))
      (reopen-spec [_] (store/reopen-spec m))
      (put-run! [_ _] (throw (ex-info "store down" {})))
      (live-runs [_ alive?] (store/live-runs m alive?))
      (claim-slot! [_ id provider owner limits alive?] (store/claim-slot! m id provider owner limits alive?))
      (release-slot! [_ id] (store/release-slot! m id))
      (finish-run! [_ rid finish] (store/finish-run! m rid finish))
      (lose-run! [_ rid owner snapshot] (store/lose-run! m rid owner snapshot))
      (mark-lost! [_ alive? snapshot-fn] (store/mark-lost! m alive? snapshot-fn))
      (run [_ rid] (store/run m rid))
      (runs [_ opts] (store/runs m opts))
      (request-cancel! [_ rid by] (store/request-cancel! m rid by))
      (lane [_ k] (store/lane m k))
      (put-lane! [_ k l] (store/put-lane! m k l))
      (bump-lane! [_ k sid] (store/bump-lane! m k sid))
      (lanes [_] (store/lanes m))
      (mark-provider! [_ p mark] (store/mark-provider! m p mark))
      (clear-provider! [_ p since] (store/clear-provider! m p since))
      (provider-marks [_] (store/provider-marks m))
      (forget-runs! [_ before] (store/forget-runs! m before))
      (close! [_] (store/close! m)))))

(deftest a-turn-that-has-not-stopped-keeps-its-worktree
  (let [dir (repo)
        g (eng {:store (store-failing-put-run)})
        path (str dir ".worktrees/exp-k")]
    (with-redefs [clajent.core/cancel! (fn [_] nil)
                  e/interrupt-settle-ms 200]
      (let [ex (try (e/spawn g {:provider "claude" :cwd dir :prompt "sleep 3" :worktree {:branch "exp/k"}})
                    nil
                    (catch Exception ex ex))]
        (is (some? ex))
        (is (str/includes? (ex-message ex) "store down"))
        (is (str/includes? (ex-message ex) (str "; kept the worktree " (.getCanonicalPath (io/file path))
                                                " and branch exp/k because the turn had not stopped"))
            (ex-message ex))
        (is (.exists (io/file path)))
        (is (str/includes? (sh dir "git" "branch" "--list" "exp/k") "exp/k"))))))

(deftest not-committed-is-only-for-a-failed-commit
  (let [dir (repo)
        g (eng)
        wt (#'clajent.internal.worktree/create! {:cwd dir :branch "exp/n"})]
    (testing "an inspection failure is an :error, not a refused commit"
      (rm-rf (io/file (:path wt) ".git"))
      (let [settled (clajent.internal.worktree/settle! wt false "m")]
        (is (some? (:error settled)))
        (is (= :inspect (:error-step settled)))))
    (testing "a failed run has no :not-committed about git"
      (let [snap (done g (e/spawn g {:provider "claude" :cwd (repo) :prompt "write x.txt then fail" :worktree true}))]
        (is (nil? (get-in snap [:worktree :error])))
        (is (not (str/includes? (str (get-in snap [:worktree :not-committed])) "git refused")))))
    (testing "a refused commit has :error-step :commit"
      (let [d (repo)
            w (#'clajent.internal.worktree/create! {:cwd d :branch "exp/c"})]
        (refuse-commits! d)
        (spit (io/file (:path w) "a.txt") "x")
        (is (= :commit (:error-step (clajent.internal.worktree/settle! w true "m"))))))))

(deftest worktree-runs-list-under-their-project-and-survive-removal
  (let [dir (repo)
        g (eng {:store (store/memory) :default-cwd dir})
        plain (done g (e/spawn g {:provider "claude" :cwd dir :prompt "hi"}))
        wt (done g (e/spawn g {:provider "claude" :cwd dir :prompt "write x.txt" :worktree {:branch "feat/l"}}))
        path (get-in wt [:worktree :path])]
    (testing "a checkout's view includes its worktree runs"
      (let [rows (e/runs g {})]
        (is (= [(:run wt) (:run plain)] (mapv :run rows)))
        (is (= [dir dir] (mapv :project-cwd rows)))
        (is (= [path dir] (mapv :cwd rows)) "each executed where it ran")
        (is (= {:branch "feat/l"} (:worktree (first rows))))
        (is (nil? (:worktree (second rows))))))
    (testing "cwd is the execution directory, so the checkout's own view excludes the worktree"
      (is (= [(:run plain)] (mapv :run (e/runs g {:cwd dir}))))
      (is (= [(:run wt)] (mapv :run (e/runs g {:cwd path})))))
    (testing "the worktree's own directory is not the project"
      (is (empty? (e/runs g {:project path}))))
    (testing "a removed worktree is still listed"
      (clajent.internal.worktree/remove! (assoc (:worktree wt) :repo dir))
      (is (not (.exists (io/file path))))
      (let [row (first (e/runs g {}))]
        (is (= (:run wt) (:run row)))
        (is (= path (:cwd row)))
        (is (= {:branch "feat/l"} (:worktree row)))
        (is (= "succeeded" (:outcome row)))))))
