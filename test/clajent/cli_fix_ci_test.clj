(ns clajent.cli-fix-ci-test
  (:require [clajent.cli-support :refer [double-files in-dir issues-repo!]]
            [clajent.cli.config]
            [clajent.cli.recipes :as recipes]
            [clajent.cli.skills :as skills]
            [clajent.cli.turn]
            [clajent.core]
            [clajent.gh]
            [clajent.git]
            [clajent.python-fixtures :as python]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clajent.worktree :as worktree]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- load! []
  (recipes/load-recipe! (str (skills/source-root) "/recipes/fix-ci.clj")))

(defn- var-of [sym] @(ns-resolve 'cj.recipes.fix-ci sym))

(defn- check [name bucket state link]
  {"name" name "state" state "bucket" bucket "workflow" "CI" "link" link
   "startedAt" "2026-10-31T10:00:00Z" "completedAt" "2026-10-31T10:05:00Z"})

(def ^:private job "https://github.com/o/r/actions/runs/1/job/")

(def ^:private checks
  [(check "lint" "pass" "SUCCESS" (str job "10"))
   (check "test" "fail" "FAILURE" (str job "11"))
   (check "build" "fail" "TIMED_OUT" (str job "12"))
   (check "deploy" "cancel" "CANCELLED" (str job "13"))
   (check "coverage" "fail" "FAILURE" "https://coverage.example/o/r/pull/42")])

(def ^:private logs
  {"11" "test\tRun tests\t2026-10-31T10:04:00Z \u001b[31mFAIL\u001b[0m clajent.a-test\n"
   "12" "build\tCompile\t2026-10-31T10:05:00Z The job exceeded the maximum time.\n"})

(defn- gh-stub
  "A clajent.gh/run double: gh pr checks prints checks, gh run view --job ID
  prints the log for ID in logs and fails for any other ID. Records each argv
  in calls."
  [calls checks logs]
  (fn [args _]
    (swap! calls conj args)
    (case (vec (take 2 args))
      ["pr" "checks"] (if (= :none checks)
                        {:exit 1 :out "" :err "no checks reported on the 'issue-1-fix' branch"}
                        {:exit (if (some #(= "fail" (get % "bucket")) checks) 1 0)
                         :out (json/write-str checks) :err ""})
      ["run" "view"] (if-let [log (get logs (nth args 3))]
                       {:exit 0 :out log :err ""}
                       (throw (ex-info "gh command failed: log not found" {:kind :command-failed}))))))

(deftest fix-ci-selects-failing-checks
  (load!)
  (let [args #(recipes/parse-args (:cj/args (skills/ns-attrs (skills/ns-form (io/file (skills/source-root) "recipes" "fix-ci.clj")))) %)
        select (var-of 'select-checks)
        job-id (var-of 'job-id)
        names #(mapv (fn [c] (get c "name")) (:selected %))]
    (testing "arguments"
      (is (= {:pr 42} (args ["42"])))
      (is (= {:pr 42 :check ["test" "build"] :repo "o/r"} (args ["42" "--check" "test" "--check" "build" "--repo" "o/r"])))
      (is (= :invalid-input (:kind (error-data #(args []))))))
    (testing "the failing checks are those in gh's fail bucket, in gh's order; cancelled ones are not"
      (is (= {:selected ["test" "build" "coverage"] :warnings []}
             (update (select checks nil) :selected #(mapv (fn [c] (get c "name")) %)))))
    (testing "--check keeps the failing checks with that exact name and warns about a name no failing check has"
      (let [result (select checks ["build" "lint" "Test" "build"])]
        (is (= ["build"] (names result)))
        (is (= ["--check \"lint\" names no failing check; failing: test, build, coverage."
                "--check \"Test\" names no failing check; failing: test, build, coverage."]
               (:warnings result)))))
    (testing "with nothing failing a --check warning lists no failing checks"
      (is (= {:selected [] :warnings ["--check \"lint\" names no failing check."]}
             (select [(first checks)] ["lint"]))))
    (testing "an Actions check's link names its job; another's does not"
      (is (= "11" (job-id (str job "11"))))
      (is (= "7" (job-id "https://ghe.example/o/r/actions/runs/3/job/7?pr=42")))
      (is (nil? (job-id "https://coverage.example/o/r/pull/42")))
      (is (nil? (job-id nil))))))

(deftest fix-ci-keeps-the-end-of-each-log
  (load!)
  (let [tail (var-of 'tail)
        read-log (var-of 'read-log)
        read-logs (var-of 'read-logs)
        bytes #(alength (.getBytes ^String % "UTF-8"))]
    (testing "a log within the limit is kept whole"
      (is (= {:text "abc\n" :bytes 4 :truncated? false} (tail "abc\n" 4))))
    (testing "a longer log keeps its end, from the first whole line"
      (is (= {:text "line three\n" :bytes 11 :truncated? true}
             (tail "line one\nline two\nline three\n" 15)))
      (let [log (apply str (for [i (range 2000)] (str "line " i "\n")))
            {:keys [text truncated?] n :bytes} (tail log 1000)]
        (is truncated?)
        (is (<= n 1000))
        (is (= n (bytes text)))
        (is (str/ends-with? log text))
        (is (str/starts-with? text "line "))
        (is (str/includes? log (str "\n" text)) "starts after a line break")))
    (testing "a cut with no line break keeps whole characters within the limit"
      (is (= {:text "bbbbb" :bytes 5 :truncated? true} (tail "aaaa\nbbbbbbbbbb" 5)))
      (is (= {:text "xxx\n" :bytes 4 :truncated? true} (tail "xxxxxxxx\n" 4)) "a final line break is not a line")
      (is (= {:text "é" :bytes 2 :truncated? true} (tail "ééé" 3))))
    (with-directory
      (fn [dir]
        (let [calls (atom [])
              ghopts {:cwd dir}]
          (with-redefs [clajent.gh/run (gh-stub calls checks logs)]
            (testing "a check's log is read from its job's failed steps, without color codes"
              (is (= {:name "test" :workflow "CI" :conclusion "FAILURE" :link (str job "11")
                      :log "test\tRun tests\t2026-10-31T10:04:00Z FAIL clajent.a-test\n"
                      :log-bytes 56 :log-truncated? false}
                     (read-log (checks 1) 1000 ghopts)))
              (is (= [["run" "view" "--job" "11" "--log-failed"]] @calls)))
            (testing "--repo reaches gh run view"
              (reset! calls [])
              (read-log (checks 1) 1000 (assoc ghopts :repo "o/r"))
              (is (= [["run" "view" "--job" "11" "--log-failed" "--repo" "o/r"]] @calls)))
            (testing "a check with no job log is kept with the reason, and gh is not run for it"
              (reset! calls [])
              (is (= {:name "coverage" :workflow "CI" :conclusion "FAILURE" :link "https://coverage.example/o/r/pull/42"
                      :log-bytes 0 :log-error "Not a GitHub Actions job, so it has no job log"}
                     (read-log (checks 4) 1000 ghopts)))
              (is (empty? @calls)))
            (testing "a log gh cannot read, or prints empty, is kept with the reason"
              (is (= "gh command failed: log not found" (:log-error (read-log (checks 3) 1000 ghopts))))
              (with-redefs [clajent.gh/run (gh-stub calls checks {"11" "\u001b[0m\n"})]
                (is (= {:log-bytes 0 :log-error "gh run view --log-failed printed no log"}
                       (select-keys (read-log (checks 1) 1000 ghopts) [:log :log-bytes :log-error]))))))
          (testing "each log is cut to an equal share of the total, up to the limit for one"
            (let [long-log (apply str (for [i (range 4000)] (str "step output " i "\n")))
                  many (vec (for [i (range 8)] (check (str "job " i) "fail" "FAILURE" (str job i))))
                  stub (gh-stub calls many (into {} (for [i (range 8)] [(str i) long-log])))]
              (with-redefs [clajent.gh/run stub]
                (let [two (read-logs (subvec many 0 2) ghopts)
                      eight (read-logs many ghopts)]
                  (is (every? #(and (:log-truncated? %) (<= (- 20000 20) (:log-bytes %) 20000)) two))
                  (is (every? #(and (:log-truncated? %) (<= (- 15000 20) (:log-bytes %) 15000)) eight))
                  (is (every? #(str/ends-with? long-log (:log %)) eight)))))))))))

(deftest fix-ci-runs-no-turn-when-nothing-fails
  (load!)
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            main (var-of '-main)
            calls (atom [])
            events (atom [])
            run (fn [checks opts]
                  (reset! calls [])
                  (reset! events [])
                  (with-redefs [clajent.gh/run (gh-stub calls checks logs)
                                clajent.gh/pr-view (fn [& _] (swap! events conj :view) {})
                                clajent.cli.turn/run-turn! (fn [& _] (swap! events conj :turn) {})]
                    (in-dir repo #(main (merge {:pr 42 :provider :codex} opts)))))
            pending (check "e2e" "pending" "IN_PROGRESS" (str job "20"))]
        (testing "no failing check: no turn, no worktree, and the result says so"
          (is (= {:pr 42 :status :nothing-to-do :reason "No check of PR 42 is failing."
                  :ci {:state :fail :counts {:pass 1 :fail 0 :pending 0 :skipping 0 :cancel 1}}
                  :checks []}
                 (run [(checks 0) (checks 3)] {})))
          (is (= [["pr" "checks" "42" "--json" "name,state,bucket,workflow,link,startedAt,completedAt"]] @calls))
          (is (= [:view] @events) "only the head read before the checks"))
        (testing "pending checks are not failing, and the result warns that they are pending"
          (is (= {:pr 42 :status :nothing-to-do :reason "No check of PR 42 is failing."
                  :ci {:state :pending :counts {:pass 1 :fail 0 :pending 1 :skipping 0 :cancel 0}}
                  :checks []
                  :warnings ["1 check is still pending and not read; run again once it finishes."]}
                 (run [(checks 0) pending] {})))
          (is (= [:view] @events) "only the head read before the checks"))
        (testing "gh reporting no checks is not a pass"
          (is (= {:pr 42 :status :nothing-to-do :reason "gh reported no checks for PR 42."
                  :ci {:state :none :counts {:pass 0 :fail 0 :pending 0 :skipping 0 :cancel 0}}
                  :checks []}
                 (run :none {:repo "o/r"})))
          (is (= ["pr" "checks" "42" "--repo" "o/r"] (subvec (first @calls) 0 5)))
          (is (= [:view] @events) "only the head read before the checks"))
        (testing "a --check that names no failing check runs no turn and names the failing ones"
          (is (= {:pr 42 :status :nothing-to-do :reason "No check --check names is failing on PR 42."
                  :ci {:state :fail :counts {:pass 1 :fail 3 :pending 0 :skipping 0 :cancel 1}}
                  :checks []
                  :warnings ["--check \"lint\" names no failing check; failing: test, build, coverage."]}
                 (run checks {:check ["lint"]})))
          (is (= 1 (count @calls)) "no log is read")
          (is (= [:view] @events) "only the head read before the checks"))
        (is (not (.exists (io/file dir "repo.worktrees"))))
        (is (= "main" (str/trim (clajent.git/git repo "branch" "--show-current"))))))))

(deftest fix-ci-runs-one-turn-in-the-worktree-of-the-pr-branch
  (load!)
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            main (var-of '-main)
            calls (atom [])
            turns (atom [])
            wt #(str dir "/repo.worktrees/" %)
            view-of (fn [branch sha] {"number" 42 "title" "Fix it" "headRefName" branch "headRefOid" sha
                                      "baseRefName" "main" "body" "Closes #1." "url" "https://github.com/o/r/pull/42"
                                      "headRepository" {"nameWithOwner" "o/r"}})
            run (fn [view checks & [opts]]
                  (reset! calls [])
                  (reset! turns [])
                  (with-redefs-fn
                    {#'skills/config-dir (constantly (io/file dir "no-user"))
                     #'clajent.cli.turn/check-provider! (constantly nil)
                     #'clajent.cli.config/fallback (constantly nil)
                     #'clajent.gh/pr-view (fn [_ _] view)
                     #'clajent.gh/run (gh-stub calls checks logs)
                     #'clajent.cli.turn/run-turn!
                     (fn [cwd request opts]
                       (swap! turns conj {:cwd cwd :prompt (:prompt request) :opts opts
                                          :claim (:owner (worktree/find repo {:path cwd}))})
                       {:status :completed :summary "Fixed the test." :data nil})}
                    #(in-dir repo (fn [] (main (merge {:pr 42 :provider :codex :no-gate true} opts))))))
            runs-view (fn [] (filterv #(= "run" (first %)) @calls))]
        (worktree/create! repo {:branch "issue-1-fix"})
        (let [sha (clajent.git/resolve-commit (wt "issue-1-fix") "HEAD")
              view (view-of "issue-1-fix" sha)]
          (testing "every failing check's log goes to one turn in the claimed worktree of the PR's branch"
            (let [result (run view (conj checks (check "e2e" "pending" "QUEUED" (str job "20"))))
                  {:keys [cwd prompt claim]} (peek @turns)]
              (is (= :completed (:status result)))
              (is (= "Fixed the test." (:summary result)))
              (is (= (wt "issue-1-fix") (:worktree result) cwd))
              (is (= "fix-ci 42" (:what claim)))
              (is (false? (:claimed? (worktree/find repo {:path (wt "issue-1-fix")}))))
              (is (= "main" (str/trim (clajent.git/git repo "branch" "--show-current"))))
              (is (= {:pr 42 :title "Fix it" :branch "issue-1-fix" :base sha}
                     (select-keys result [:pr :title :branch :base])))
              (is (= {:state :fail :counts {:pass 1 :fail 3 :pending 1 :skipping 0 :cancel 1}} (:ci result)))
              (is (= [{:name "test" :workflow "CI" :conclusion "FAILURE" :link (str job "11")
                       :log-bytes 56 :log-truncated? false}
                      {:name "build" :workflow "CI" :conclusion "TIMED_OUT" :link (str job "12")
                       :log-bytes 70 :log-truncated? false}
                      {:name "coverage" :workflow "CI" :conclusion "FAILURE" :link "https://coverage.example/o/r/pull/42"
                       :log-bytes 0 :log-error "Not a GitHub Actions job, so it has no job log"}]
                     (:checks result)))
              (is (= [["run" "view" "--job" "11" "--log-failed"] ["run" "view" "--job" "12" "--log-failed"]] (runs-view)))
              (is (= ["1 check is still pending and not read; run again once it finishes."] (:warnings result)))
              (is (not (contains? result :created?)))
              (is (str/starts-with? prompt "Fix the failing CI checks of the pull request below on the current branch"))
              (is (str/includes? prompt "Do not commit, push, or rerun CI."))
              (is (str/includes? prompt "Run the project's checks"))
              (is (str/includes? prompt "Title: Fix it\nBranch: issue-1-fix -> main\n\nDescription:\nCloses #1.\n\n"))
              (is (str/includes? prompt (str "Failing checks:\n\n"
                                             "1. test (workflow CI): FAILURE\nLink: " job "11\nLog of the failed steps:\n"
                                             "test\tRun tests\t2026-10-31T10:04:00Z FAIL clajent.a-test\n\n\n"
                                             "2. build (workflow CI): TIMED_OUT\nLink: " job "12\nLog of the failed steps:\n")))
              (is (str/ends-with? prompt (str "3. coverage (workflow CI): FAILURE\n"
                                              "Link: https://coverage.example/o/r/pull/42\n"
                                              "No log: Not a GitHub Actions job, so it has no job log")))
              (is (not (str/includes? prompt "e2e")))
              (is (not (str/includes? prompt "deploy")))))
          (testing "--check reads and gives the turn only the checks it names, and --repo reaches gh"
            (let [result (run view checks {:check ["build"] :repo "o/r"})]
              (is (= ["build"] (mapv :name (:checks result))))
              (is (= [["run" "view" "--job" "12" "--log-failed" "--repo" "o/r"]] (runs-view)))
              (is (= ["pr" "checks" "42" "--repo" "o/r"] (subvec (first @calls) 0 5)))
              (is (str/includes? (:prompt (peek @turns)) "1. build (workflow CI): TIMED_OUT"))
              (is (not (str/includes? (:prompt (peek @turns)) "test (workflow")))
              (is (not (contains? result :warnings)))))
          (testing "the run's options reach the turn"
            (run view checks {:budget-usd 2.0})
            (let [{:keys [opts]} (peek @turns)]
              (is (= {:pr 42 :base sha :tier nil :no-gate true :ambient nil}
                     (select-keys opts [:pr :base :tier :no-gate :ambient])))
              (is (= 2M (:limit (:budget opts))))
              (is (= :codex (:provider (:fragment opts))))))
          (testing "a dirty worktree is refused before any log is read or any turn runs"
            (write! (wt "issue-1-fix") "dirty.txt" "x")
            (is (= :dirty-worktree (:kind (error-data #(run view checks)))))
            (is (empty? (runs-view)))
            (is (empty? @turns))
            (io/delete-file (io/file (wt "issue-1-fix") "dirty.txt"))))
        (testing "a worktree made for a PR whose head is not the branch's HEAD is removed again, before any log or turn"
          (clajent.git/git repo "branch" "issue-4-fix")
          (is (= :stale-branch (:kind (error-data #(run (view-of "issue-4-fix" (apply str (repeat 40 "0"))) checks)))))
          (is (empty? (runs-view)))
          (is (empty? @turns))
          (is (not (.exists (io/file (wt "issue-4-fix")))))
          (is (worktree/branch-exists? repo "issue-4-fix")))))))

(deftest fix-ci-gives-the-turn-each-check's-link
  (load!)
  (with-redefs [clajent.gh/run (gh-stub (atom []) checks {})]
    (let [entries ((var-of 'read-logs) [(checks 1) (checks 4)] {:cwd "/nowhere"})
          text ((var-of 'prompt) {"title" "Fix it" "headRefName" "issue-1-fix" "baseRefName" "main" "body" ""}
                                 entries false)]
      (is (= ["gh command failed: log not found" "Not a GitHub Actions job, so it has no job log"]
             (mapv :log-error entries)))
      (testing "an Actions check whose log gh cannot read"
        (is (str/includes? text (str "1. test (workflow CI): FAILURE\nLink: " job "11\n"
                                     "No log: gh command failed: log not found\n\n"))))
      (testing "a check that is not an Actions job"
        (is (str/ends-with? text (str "2. coverage (workflow CI): FAILURE\n"
                                      "Link: https://coverage.example/o/r/pull/42\n"
                                      "No log: Not a GitHub Actions job, so it has no job log")))))))

(deftest fix-ci-refuses-checks-read-at-another-head
  (load!)
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            g #(apply clajent.git/git repo %&)
            remote (str (io/file dir "remote.git"))
            main (var-of '-main)
            real-git clajent.git/git
            stub (gh-stub (atom []) checks logs)
            events (atom [])
            views (atom [])
            ;; Each gh pr view returns the next of responses, then the last one again.
            run (fn [responses]
                  (reset! events [])
                  (reset! views responses)
                  (with-redefs-fn
                    {#'clajent.git/git (fn [cwd & args]
                                         (if (= ["remote" "get-url" "upstream"] (vec args))
                                           "git@github.com:o/r.git"
                                           (apply real-git cwd args)))
                     (ns-resolve 'cj.recipes.address-review 'sleep!) (fn [_] (swap! events conj :sleep))
                     #'skills/config-dir (constantly (io/file dir "no-user"))
                     #'clajent.cli.turn/check-provider! (constantly nil)
                     #'clajent.cli.config/fallback (constantly nil)
                     #'clajent.gh/pr-view (fn [_ _]
                                            (swap! events conj :view)
                                            (let [view (first @views)]
                                              (swap! views #(if (next %) (next %) %))
                                              view))
                     #'clajent.gh/run (fn [args opts]
                                        (swap! events conj (vec (take 2 args)))
                                        (stub args opts))
                     #'clajent.cli.turn/run-turn! (fn [& _]
                                                    (swap! events conj :turn)
                                                    {:status :completed :summary "Fixed." :data nil})}
                    #(in-dir repo (fn [] (main {:pr 42 :provider :codex :no-gate true})))))
            wt (str dir "/repo.worktrees/issue-1-fix")]
        ;; The PR's branch is pushed, so check-branch! waits for the PR to reach its HEAD.
        (g "branch" "issue-1-fix")
        (g "init" "-q" "--bare" remote)
        (g "remote" "add" "upstream" remote)
        (g "push" "-q" "-u" "upstream" "issue-1-fix")
        (let [sha (clajent.git/resolve-commit repo "issue-1-fix")
              old {"number" 42 "title" "Fix it" "headRefName" "issue-1-fix" "headRefOid" "old"
                   "baseRefName" "main" "body" "" "url" "https://github.com/o/r/pull/42"
                   "headRepository" {"nameWithOwner" "o/r"}}
              current (assoc old "headRefOid" sha)]
          (testing "a push between the head read and the checks read stops before any worktree, log or turn"
            (is (= {:kind :stale-checks :checks-head "old" :head-sha sha} (error-data #(run [old current]))))
            (is (= [:view ["pr" "checks"] :view] @events))
            (is (not (.exists (io/file wt)))))
          (testing "check-branch! settling on a newer head than the checks' removes the worktree, before any log or turn"
            (is (= {:kind :stale-checks :checks-head "old" :head-sha sha} (error-data #(run [old old current]))))
            (is (= [:view ["pr" "checks"] :view :sleep :view] @events))
            (is (not (.exists (io/file wt))))
            (is (worktree/branch-exists? repo "issue-1-fix")))
          (testing "the same run with the checks read at HEAD runs the turn"
            (is (= :completed (:status (run [current]))))
            (is (= [:view ["pr" "checks"] :view ["run" "view"] ["run" "view"] :turn] @events))))))))

(deftest fix-ci-returns-the-turn's-changes-through-the-double
  (load!)
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            g #(apply clajent.git/git repo "-c" "user.email=t@example.invalid" "-c" "user.name=T"
                      "-c" "commit.gpgSign=false" "-c" "core.hooksPath=/dev/null" %&)
            binary (python/fixture "provider.py")
            main (var-of '-main)
            real clajent.core/run!
            requests (atom [])
            calls (atom [])]
        (.setExecutable (io/file binary) true)
        (write! repo ".gitignore" double-files)
        (g "add" ".gitignore")
        (g "commit" "-q" "-m" "ignore")
        (g "switch" "-q" "-c" "issue-1-fix")
        (spit (str repo "/fixture.json") (json/write-str {"write_file" "a.txt" "text" "Fixed the failing test; checks pass."}))
        (let [view {"number" 42 "title" "Fix it" "headRefName" "issue-1-fix" "baseRefName" "main" "body" ""
                    "url" "https://github.com/o/r/pull/42" "headRefOid" (str/trim (g "rev-parse" "HEAD"))}
              result (with-redefs [skills/config-dir (constantly (io/file dir "no-user"))
                                   clajent.gh/pr-view (fn [_ _] view)
                                   clajent.gh/run (gh-stub calls checks logs)
                                   clajent.core/run! (fn [request & [execution-options]]
                                                       (swap! requests conj (select-keys request [:provider :output-schema]))
                                                       (real request (assoc execution-options :binary binary)))]
                       (in-dir repo #(main {:pr 42 :check ["test"] :provider :codex :no-gate true})))]
          (is (= :completed (:status result)))
          (is (= [{:provider :codex}] @requests) "one turn, with no output schema")
          (is (= "Fixed the failing test; checks pass." (:summary result)))
          (is (= repo (:worktree result)))
          (is (= #{"a.txt"} (set (map :path (:diff-stat result)))))
          (is (some? (:changes result)))
          (is (= ["test"] (mapv :name (:checks result))))
          (is (not (contains? result :data))))))))
