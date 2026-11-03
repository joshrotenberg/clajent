(ns clajent.cli-ship-test
  (:require [clajent.cli-support :refer [cj! fake-issue-view in-dir issues-repo!]]
            [clajent.cli.config :as config]
            [clajent.cli.recipes :as recipes]
            [clajent.cli.runs :as runs]
            [clajent.cli.skills :as skills]
            [clajent.durable :as durable]
            [clajent.gh]
            [clajent.git :as git]
            [clajent.internal.tools :as tools]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clajent.worktree :as worktree]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- load! []
  (recipes/load-recipe! (str (skills/source-root) "/recipes/ship.clj")))

(defn- var-of [sym] (ns-resolve 'cj.recipes.ship sym))

(defn- v [sym] @(var-of sym))

(def ^:private defaults {:findings "high,medium" :remote "origin" :base "main"})

;; A repository with a bare origin, and the gh, check and turn doubles

(defn- setup!
  "A repository at dir/repo with a check recipe, pushed to a bare origin, and
  a worktree on issue-N-fix-N for each [N file] of changes, with file
  written there and not committed."
  [dir changes]
  (let [repo (issues-repo! dir)
        remote (str dir "/remote.git")]
    (git/git dir "init" "-q" "--bare" remote)
    (git/git repo "remote" "add" "origin" remote)
    (doseq [[k value] {"user.email" "t@example.invalid" "user.name" "T" "commit.gpgSign" "false"
                       "core.hooksPath" "/dev/null"}]
      (git/git repo "config" k value))
    (write! repo ".cj/recipes/check.clj" "(ns cj.project.check \"Check.\")\n(defn -main [& _] {:ok? true})\n")
    (git/git repo "add" ".cj")
    (git/git repo "commit" "-q" "-m" "chore: add a check")
    (git/git repo "push" "-q" "origin" "main")
    {:dir dir :repo repo :remote remote
     :worktrees (into {} (for [[n file] changes
                               :let [{path :path} (worktree/create! repo {:branch (str "issue-" n "-fix-" n)})]]
                           (do (write! path file (str "change for " n "\n"))
                               [n path])))}))

(defn- url [n] (str "https://github.com/o/r/pull/" n))

(defn- remote-head [remote branch]
  (try (git/resolve-commit remote (str "refs/heads/" branch)) (catch Exception _ nil)))

(defn- fake-gh
  "A gh double over the bare remote, behind gh/run's own option check (the
  one clajent.internal.tools/run makes). Pull requests are (:prs @state) by
  number, from 12 on, each from :head-repo (default o/r) into :base. A pull
  request's head is its branch on the remote, reported (:lag @state) reads
  late after each push. pr merge moves the remote's main to the head, which
  must include main, unless (:queue? @state), when it leaves the pull request
  open as a merge queue does. pr checks reports the buckets of the first
  of (:ci @state), a vector of bucket vectors, one per read with the last
  repeated (default no checks). pr ready --undo makes a draft. Each argv is
  kept under (:calls @state)."
  [remote state events]
  (let [flag (fn [args f] (second (drop-while #(not= f %) args)))
        reported (fn [n]
                   (let [actual (remote-head remote (get-in @state [:prs n :branch]))
                         {:keys [seen left]} (get-in @state [:heads n])
                         left (if (some? left) left (:lag @state 0))]
                     (cond (= actual seen) seen
                           (pos? left) (do (swap! state assoc-in [:heads n] {:seen seen :left (dec left)}) seen)
                           :else (do (swap! state assoc-in [:heads n] {:seen actual}) actual))))
        out (fn [x] {:exit 0 :out (json/write-str x) :err ""})
        done {:exit 0 :out "" :err ""}]
    (fn [args options]
      (tools/options! options tools/execution-keys)
      (tools/directory! (:cwd options))
      (swap! state update :calls (fnil conj []) args)
      (let [[cmd sub item] args
            n (some-> item parse-long)
            fields (some-> (flag args "--json") (str/split #","))]
        (swap! events conj (keyword (str cmd "-" sub (when (= "view" sub) (str "-" (str/join "+" fields))))))
        (case [cmd sub]
          ["pr" "list"] (let [b (flag args "--head")]
                          (out (vec (for [[n p] (sort (:prs @state))
                                          :when (and (= b (:branch p)) (= "OPEN" (:state p)))]
                                      {"number" n "url" (url n) "headRefName" b "isDraft" (:draft? p)
                                       "baseRefName" (:base p "main")
                                       "headRepository" {"nameWithOwner" (:head-repo p "o/r")}}))))
          ["pr" "create"] (let [n (+ 12 (count (:prs @state)))]
                            (swap! state assoc-in [:prs n] {:branch (flag args "--head") :base (flag args "--base")
                                                            :title (flag args "--title") :body (flag args "--body")
                                                            :draft? true :state "OPEN"})
                            {:exit 0 :out (str "Creating pull request\n" (url n) "\n") :err ""})
          ["pr" "view"] (let [p (get-in @state [:prs n])]
                          (out (into {} (for [f fields]
                                          [f (case f
                                               "headRefOid" (reported n)
                                               "state" (:state p)
                                               "body" (:body p)
                                               "isDraft" (:draft? p))]))))
          ["pr" "edit"] (do (swap! state assoc-in [:prs n :body] (flag args "--body")) done)
          ["pr" "ready"] (do (swap! state assoc-in [:prs n :draft?] (boolean (some #{"--undo"} args))) done)
          ["pr" "checks"] (let [[now & more] (or (seq (:ci @state)) [[]])]
                            (when more (swap! state assoc :ci (vec more)))
                            (out (vec (for [b now] {"name" (str b "-check") "state" (str/upper-case b) "bucket" b}))))
          ["pr" "merge"] (let [sha (flag args "--match-head-commit")]
                           (when-not (= sha (remote-head remote (get-in @state [:prs n :branch])))
                             (throw (ex-info "The head moved" {:kind :command-failed})))
                           (if (:queue? @state)
                             (swap! state update :queued (fnil conj []) n)
                             (do (git/git remote "merge-base" "--is-ancestor" "refs/heads/main" sha)
                                 (git/git remote "update-ref" "refs/heads/main" sha)
                                 (swap! state #(-> % (assoc-in [:prs n :state] "MERGED")
                                                   (update :merged (fnil conj []) [n (nth args 3)])))))
                           done)
          (throw (ex-info (str "Unexpected gh call " (pr-str args)) {:args args})))))))

(defn- branch-of [checkout] (str/trim (git/git checkout "branch" "--show-current")))

(def ^:private passing
  {:ok? true :failed [] :skipped [:plugin]
   :steps {:bb-test {:ok? true} :links {:ok? true} :plugin {:ok? true :skipped? true}}})

(def ^:private finding {"severity" "high" "file" "a.txt" "summary" "Fix a"})

(defn- worktree-of [repo state pr]
  (:path (worktree/find repo {:branch (get-in @state [:prs pr :branch])})))

(defn- fixing
  "An address turn that writes fix-PR.txt in the pull request's worktree and
  reports its finding fixed."
  [repo state]
  (fn [packet {:keys [pr]}]
    (spit (io/file (worktree-of repo state pr) (str "fix-" pr ".txt")) (str "fix for " pr "\n"))
    {:status :completed :findings {:selected 1 :total 1 :severities ["high" "medium"] :skipped []}
     :addressed [{:number 1 :finding (first (get-in packet [:review "findings"])) :status :fixed :note "Fixed it."}]
     :summary "Fixed." :cost-usd 0.2M}))

(defn- declining
  "An address turn that declines its finding with a reason."
  [packet _]
  {:status :completed :findings {:selected 1 :total 1 :severities ["high" "medium"]}
   :addressed [{:number 1 :finding (first (get-in packet [:review "findings"])) :status :declined
                :note "Renaming it would break the public API."}]
   :summary "Declined." :cost-usd 0.2M})

(defn- with-ship
  "Call f in repo with gh, the check, the review and address turns and the
  head wait's sleep replaced by doubles that log to events."
  [{:keys [dir repo remote]} state events {:keys [check address]} f]
  (with-redefs-fn {#'config/user-file (constantly (io/file dir "no-user" "cj.edn"))
                   #'skills/config-dir (constantly (io/file dir "no-user"))
                   #'clajent.gh/issue-view fake-issue-view
                   #'clajent.gh/run (fake-gh remote state events)
                   #'runs/default-root (constantly (str dir "/no-runs"))
                   (var-of 'remote-repository) (constantly "github.com/o/r")
                   (var-of 'run-check!) (fn [checkout _]
                                          (swap! events conj [:check (branch-of checkout)])
                                          ((or check (constantly passing)) checkout))
                   (var-of 'review-turn!) (fn [checkout {:keys [pr]}]
                                            (swap! events conj [:review pr])
                                            {:pr pr :repo "o/r" :status :completed :head (git/resolve-commit checkout "HEAD")
                                             :review {"verdict" "comment" "summary" "One." "findings" [finding]}
                                             :cost-usd 0.1M})
                   (var-of 'address-turn!) (fn [packet args]
                                             (swap! events conj [:address (:pr args)])
                                             ((or address (fixing repo state)) packet args))
                   (var-of 'sleep!) (fn [_] (swap! events conj :sleep))}
    #(in-dir repo f)))

(defn- durable-run
  "A function that runs, or resumes, ship with args in the durable run id
  under dir, inside with-ship's doubles."
  [{:keys [dir] :as env} state events doubles id args]
  (let [options {:name "ship" :id id :root (str dir "/runs-root")}]
    #(with-ship env state events doubles
       (fn []
         (durable/run! options
                       (fn [ctx]
                         (with-bindings {#'runs/*context* ctx #'clajent.cli.runs/*id* id}
                           ((v '-main) (merge defaults args)))))))))

(defn- subjects [dir rev]
  (vec (remove str/blank? (str/split-lines (git/git dir "log" "--format=%s" rev)))))

;; Pure parts

(deftest arguments-and-settings
  (load!)
  (let [args #(recipes/parse-args (:cj/args (skills/ns-attrs (skills/ns-form (io/file (skills/source-root) "recipes" "ship.clj")))) %)
        parse-issues (v 'parse-issues)
        settings (v 'settings)
        commit-message (v 'commit-message)]
    (is (= (assoc defaults :worktree ["a" "b"]) (args ["a" "b"])))
    (is (= ["17,18" "19"] (:issues (args ["--issues" "17,18" "--issues" "19"]))))
    (is (true? (:merge (args ["a" "--merge"]))))
    (is (= [17 18 19] (parse-issues ["17,18" " 19 "])))
    (is (= :invalid-input (:kind (error-data #(parse-issues ["17,x"])))))
    (is (= 17 ((v 'branch-issue) "issue-17-fix-it")))
    (is (nil? ((v 'branch-issue) "fix-it")))
    (testing ":merge-method and :check-args under :recipes ship"
      (is (= {:merge-method :squash :check-args []} (settings {})))
      (is (= {:merge-method :merge :check-args ["--require-pod"]}
             (settings {:recipes {'ship {:merge-method :merge :check-args ["--require-pod"]}}})))
      (is (= :invalid-config (:kind (error-data #(settings {:recipes {'ship {:merge-method :octopus}}})))))
      (is (= :invalid-config (:kind (error-data #(settings {:recipes {'ship {:check-args "--require-pod"}}}))))))
    (testing "a conventional commit message from the issue's title"
      (is (= "feat: ship recipe" (commit-message {"title" "feat: ship recipe"})))
      (is (= "feat: Add a thing" (commit-message {"title" "Add a thing"})))
      (is (= "fix: Crash on start" (commit-message {"title" "Crash on start" "labels" [{"name" "bug"}]})))
      (is (nil? (commit-message nil))))
    (testing "a check report's counts"
      (is (= {:ok? true :revision "abc" :counts {:passed 2 :failed 0 :skipped 1} :skipped [:plugin]}
             ((v 'check-summary) passing "abc")))
      (is (= {:ok? false :revision "abc" :counts {:passed 0 :failed 0 :skipped 0} :error "no report"}
             ((v 'check-summary) {:ok? false :error "no report"} "abc"))))))

(deftest choices-and-merge-rules
  (load!)
  (let [summary-choices (v 'summary-choices)
        decisions (v 'decisions)
        merge-blockers (v 'merge-blockers)]
    (testing "items under a Decisions, Choices or Open questions heading of the turn's summary"
      (is (= ["Keep the old flag" "Name it ship"]
             (summary-choices "Changed x.\n\n## Decisions for review\n\n- Keep the old flag\n- Name it ship\n\nChecks pass.\n- Not one")))
      (is (= ["Which default?"] (summary-choices "Done.\n**Open questions:**\n1. Which default?\n")))
      (is (= [] (summary-choices "Decisions were made to keep it small.\n- Not a choice")))
      (is (= [] (summary-choices "Choices:\n- None.\n"))))
    (testing "declined findings with a reason and the turn's choices are for a person"
      (let [addressed [{:number 1 :finding {"severity" "high" "file" "a.clj"} :status :fixed :note "Done."}
                       {:number 2 :finding {"severity" "medium" "file" "b.clj" "summary" "Rename"} :status :declined
                        :note "The name is public API."}
                       {:number 3 :finding {"severity" "medium" "file" "c.clj"} :status :declined :note " "}]
            ds (decisions "Choices:\n- Keep the flag\n" addressed)]
        (is (= [{:kind :declined-finding :finding 2 :severity "medium" :file "b.clj" :summary "Rename"
                 :reason "The name is public API." :recommendation "merge"}
                {:kind :turn-choice :choice "Keep the flag" :recommendation "hold"}]
               ds))
        (is (= "hold" ((v 'recommendation) ds)))
        (is (= "merge" ((v 'recommendation) (take 1 ds))))
        (is (= [3] ((v 'unresolved) addressed)) "a decline without a reason is not resolved")))
    (testing "each merge condition blocks a merge by itself"
      (let [ok {:head "abc" :pr-head "abc" :includes-main? true :check {:ok? true :revision "abc"}
                :addressed [{:number 1 :status :fixed :note "x"} {:number 2 :status :declined :note "Reason."}]
                :branch "b" :batch {:ok? true :heads {"b" "tested"}} :untested []
                :decisions [{:kind :turn-choice}] :decision "merge"}
            kinds #(mapv :kind (merge-blockers %))]
        (is (= [] (kinds ok)))
        (is (= [] (kinds (assoc ok :batch nil :decisions [] :decision nil))) "a single branch without choices")
        (is (= [:behind-main] (kinds (assoc ok :includes-main? false))))
        (is (= [:head-not-reported] (kinds (assoc ok :pr-head "old"))))
        (is (= [:check-not-passed] (kinds (assoc-in ok [:check :ok?] false))))
        (is (= [:check-not-passed] (kinds (assoc-in ok [:check :revision] "older"))) "a check of another commit")
        (is (= [:unresolved-findings] (kinds (update ok :addressed conj {:number 3 :status :unclear :note "?"}))))
        (is (= [:unresolved-findings] (kinds (update ok :addressed conj {:number 3 :status :declined :note ""}))))
        (is (= [:batch-failed] (kinds (assoc-in ok [:batch :ok?] false))))
        (is (= [{:kind :batch-stale :tested "tested" :commits ["c1"]}]
               (merge-blockers (assoc ok :untested ["c1"])))
            "a commit since the head the batch tested")
        (is (= [:batch-stale] (kinds (assoc-in ok [:batch :heads] {}))) "a branch the batch did not test")
        (is (= [:decision-open] (kinds (assoc ok :decision nil))))
        (is (= [:decision-open] (kinds (assoc ok :decision "hold"))))
        (is (= [:merge-conflict :behind-main]
               (kinds (assoc ok :problem :merge-conflict :paths ["a"] :includes-main? false))))
        (is (= [{:kind :dirty-worktree :paths ["stray.txt"]}]
               (merge-blockers (assoc ok :problem :dirty-worktree :paths ["stray.txt"]))))
        (testing "GitHub's checks: passing or none pass, failing, pending or unnamed ones block"
          (is (= [] (kinds (assoc ok :ci {:state :pass}))))
          (is (= [] (kinds (assoc ok :ci {:state :none}))) "a repository without hosted checks")
          (is (= [{:kind :ci-failing :counts {:fail 1}}] (merge-blockers (assoc ok :ci {:state :fail :counts {:fail 1}}))))
          (is (= [:ci-pending] (kinds (assoc ok :ci {:state :pending}))))
          (is (= [:ci-unknown] (kinds (assoc ok :ci {:state :unknown})))))))
    (testing "outside a durable run a choice has no answer and no gate"
      (is (= {:decision nil} ((v 'decide!) {:pr {:number 12} :decisions [{:kind :turn-choice}]})))
      (is (= {:decision "merge"} ((v 'decide!) {:pr {:number 12} :decisions []}))))))

(deftest the-result-section
  (load!)
  (let [with-result (v 'with-result)
        batch-line (v 'batch-line)
        p {:pr {:number 12} :checks [{:ok? true :revision "0123456789" :counts {:passed 8 :failed 0 :skipped 1}}]
           :review {:review {"verdict" "comment" "findings" [{} {}]} :cost-usd 0.1M}
           :address {:status :completed :findings {:selected 1 :severities ["high" "medium"]}
                     :addressed [{:number 1 :finding {"severity" "high" "file" "a.clj" "line" 3} :status :fixed
                                  :note "Off\nby one."}]
                     :cost-usd 0.2M}
           :work {:cost-usd 0.7M}
           :decisions [{:kind :turn-choice :choice "Keep the flag" :recommendation "hold"}]}
        section ((v 'result-section) {:base "main"} {:ok? true :prs [12 13] :any-order? true :shared {}} p)]
    (is (= (str/join "\n" ["## Result" ""
                           "- Check passed on `0123456`: 8 passed, 0 failed, 1 skipped."
                           "- Review: comment, 2 findings, 1 addressed (high, medium):"
                           "  - 1. [high] `a.clj:3`: fixed. Off by one."
                           "- Batch: merges onto main with #13 in any order; the check passed on all of them."
                           "- Waiting on a person:"
                           "  - Keep the flag (recommended: hold)"
                           "- Cost: $1.00 (work $0.70, review $0.10, address $0.20)."])
           section))
    (testing "the section replaces the one an earlier run wrote, and keeps what is around it"
      (let [once (with-result "## Summary\n\nPlan." section)]
        (is (str/starts-with? once "## Summary\n\nPlan.\n\n<!-- cj ship: result -->\n## Result\n"))
        (is (str/ends-with? once "\n<!-- /cj ship: result -->\n"))
        (is (= "## Summary\n\nPlan.\n\n<!-- cj ship: result -->\n## Result\n\nNew.\n<!-- /cj ship: result -->\n"
               (with-result once "## Result\n\nNew.")))
        (is (= (str "## Summary\n\nPlan.\n\n<!-- cj ship: result -->\n## Result\n\nNew.\n<!-- /cj ship: result -->\n"
                    "\n## Notes\n\nA person's note.\n")
               (with-result (str once "\n## Notes\n\nA person's note.\n") "## Result\n\nNew."))
            "text a person added after the section"))
      (testing "an opening marker without its end keeps what follows it"
        (let [orphan "Plan.\n\n<!-- cj ship: result -->\nA person's note.\n"
              written (with-result orphan "## Result")]
          (is (= (str "Plan.\n\n<!-- cj ship: result -->\nA person's note.\n\n"
                      "<!-- cj ship: result -->\n## Result\n<!-- /cj ship: result -->\n")
                 written))
          (is (= (str "Plan.\n\n<!-- cj ship: result -->\nA person's note.\n\n"
                      "<!-- cj ship: result -->\n## Result 2\n<!-- /cj ship: result -->\n")
                 (with-result written "## Result 2"))))))
    (testing "a batch whose branches change the same file merges in the order listed"
      (is (= (str "Batch: merges onto main with #12 in the order listed (#12, #13); the check passed on all of them."
                  " They change the same file: `README.md`.")
             (batch-line "main" {:ok? true :prs [12 13] :any-order? false :shared {"README.md" [12 13]}} 13)))
      (is (str/includes? (batch-line "main" {:ok? false :prs [12 13] :conflict {:pr 13 :paths ["a.clj"]}} 12)
                         "conflicts at #13 in `a.clj`")))))

(deftest work-results-and-targets
  (load!)
  (with-directory
    (fn [dir]
      (let [{:keys [repo remote worktrees] :as env} (setup! dir {7 "seven.txt" 8 "eight.txt"})
            targets (v 'targets)
            opts {:base "main" :remote "origin"}
            root (str dir "/runs")
            result {:issues [{:issue 7 :worktree (worktrees 7) :summary "Seven." :cost-usd 0.5M :provider :claude}
                             {:issue 8 :worktree (worktrees 8) :summary "Eight."}]
                    :overlap {"README.md" [7 8]}}]
        (testing "work entries carry the paths each issue shares with the others of its run"
          (is (= {"README.md" [8]} (:overlap (first ((v 'work-entries) result)))))
          (durable/run! {:name "work-issues" :id "work-1" :root root :input {:recipe "work-issues"}} (fn [_] result))
          (is (= {:issue 7 :summary "Seven." :cost-usd 0.5M :provider :claude :overlap {"README.md" [8]}}
                 ((v 'work-for) ((v 'saved-work-results) root) (worktrees 7))))
          (is (nil? ((v 'work-for) ((v 'saved-work-results) (str dir "/none")) (worktrees 7)))))
        (testing "worktrees by path and by issue, in order"
          (is (= [{:worktree (worktrees 8) :branch "issue-8-fix-8"} {:worktree (worktrees 7) :branch "issue-7-fix-7"}]
                 (targets repo opts ["../repo.worktrees/issue-8-fix-8"] [7]))))
        (testing "what ship cannot work on is refused"
          (is (= :invalid-input (:kind (error-data #(targets repo opts [] [])))))
          (is (= :invalid-input (:kind (error-data #(targets repo opts [repo] [])))) "the main checkout")
          (is (= :invalid-input (:kind (error-data #(targets repo opts [(worktrees 7)] [7])))) "given twice")
          (is (= :worktree-not-found (:kind (error-data #(targets repo opts [(str dir "/elsewhere")] [])))))
          (is (= :worktree-not-found (:kind (error-data #(targets repo opts [] [9]))))))
        (testing "a worktree a live process claims, as a running turn does, is refused"
          (worktree/claim! repo (worktrees 7) {:what "work-issue 7"})
          (is (= :worktree-claimed (:kind (error-data #(targets repo opts [(worktrees 7)] [])))))
          (worktree/release! repo (worktrees 7)))
        (testing "a linked worktree on the base branch is refused before anything is pushed"
          (let [main-wt (str dir "/main-wt")
                before (git/resolve-commit remote "refs/heads/main")
                events (atom [])]
            ;; The main checkout is on another branch, and main, with a commit nobody reviewed, is in a worktree.
            (git/git repo "switch" "-q" "-c" "elsewhere")
            (git/git repo "worktree" "add" "-q" main-wt "main")
            (write! main-wt "extra.txt" "extra\n")
            (git/git main-wt "add" "extra.txt")
            (git/git main-wt "commit" "-q" "-m" "feat: not reviewed")
            (is (= {:kind :invalid-input :branch "main"}
                   (select-keys (error-data #(targets repo opts [main-wt] [])) [:kind :branch])))
            (is (= :invalid-input (:kind (error-data #(with-ship env (atom {}) events {}
                                                        (fn [] ((v '-main) (assoc defaults :worktree [main-wt]))))))))
            (is (empty? @events) "no check and no gh call")
            (is (= before (git/resolve-commit remote "refs/heads/main")))))
        (testing "a worktree on the branch the remote names as its default is refused, whatever --base is"
          (let [trunk-wt (str dir "/trunk-wt")]
            (git/git repo "worktree" "add" "-q" "-b" "trunk" trunk-wt "main")
            (git/git repo "update-ref" "refs/remotes/origin/trunk" "refs/heads/main")
            (git/git repo "symbolic-ref" "refs/remotes/origin/HEAD" "refs/remotes/origin/trunk")
            (is (= {:kind :invalid-input :branch "trunk"}
                   (select-keys (error-data #(targets repo opts [trunk-wt] [])) [:kind :branch])))
            (is (= [{:worktree (worktrees 7) :branch "issue-7-fix-7"}] (targets repo opts [] [7])))))
        (testing "a project without a check recipe is refused before anything runs"
          (let [events (atom [])]
            (git/git repo "rm" "-q" "-r" ".cj")
            (is (= :no-check-recipe (:kind (error-data #(with-ship env (atom {}) events {}
                                                          (fn [] ((v '-main) (assoc defaults :worktree [(worktrees 7)]))))))))
            (is (empty? @events))))))))

;; Whole runs

(deftest ship-takes-a-worktree-to-a-merged-pull-request
  (load!)
  (with-directory
    (fn [dir]
      (let [{:keys [repo remote worktrees] :as env} (setup! dir {7 "seven.txt"})
            wt (worktrees 7)
            state (atom {:lag 2})
            events (atom [])
            work (write! dir "work.edn" (pr-str {:issues [{:issue 7 :worktree wt :status :completed :summary "Made seven."
                                                           :provider :claude :tier :default :cost-usd 0.5M}]
                                                 :overlap {}}))
            result (with-ship env state events {}
                     #((v '-main) (assoc defaults :worktree [wt] :result work :merge true :repo "o/r")))
            p (first (:prs result))]
        (testing "the steps run in order, and each review starts only once GitHub reports the pushed head"
          (is (= [[:check "issue-7-fix-7"]
                  :pr-list :pr-create
                  :pr-view-headRefOid :sleep :pr-view-headRefOid :sleep :pr-view-headRefOid
                  [:review 12] [:address 12]
                  [:check "issue-7-fix-7"]
                  :pr-view-headRefOid :sleep :pr-view-headRefOid :sleep :pr-view-headRefOid
                  :pr-view-body+isDraft :pr-edit :pr-ready
                  :pr-view-state+headRefOid :pr-view-state+headRefOid :pr-checks :pr-merge :pr-view-state]
                 @events)))
        (testing "--repo goes into each gh argv, and gh/run gets execution options only"
          (is (every? (fn [args] (= ["--repo" "o/r"] (take 2 (drop-while #(not= "--repo" %) args))))
                      (:calls @state)))
          (is (= #{"list" "create" "view" "edit" "ready" "checks" "merge"} (set (map second (:calls @state))))))
        (testing "the commits, the draft with the work result as its body, and the Result section"
          (is (= ["fix: address review findings on #12" "feat: Fix 7" "chore: add a check" "init"]
                 (subjects remote "refs/heads/main")))
          (let [{:keys [body title base draft?]} (get-in @state [:prs 12])]
            (is (= ["Fix 7" "main" false] [title base draft?]))
            (is (str/starts-with? body (str "## Summary\n\nMade seven.\n\nCloses #7.\n\n## Work\n\n"
                                            "- Turn: claude, tier default, completed, $0.50\n")))
            (is (str/includes? body (str "<!-- cj ship: result -->\n## Result\n\n- Check passed on `"
                                         (subs (:head p) 0 7) "`: 2 passed, 0 failed, 1 skipped.")))
            (is (str/includes? body "  - 1. [high] `a.txt`: fixed. Fixed it."))
            (is (str/includes? body "- Cost: $0.80 (work $0.50, review $0.10, address $0.20)."))))
        (testing "the merge, by squash, and the cleanup"
          (is (= [[12 "--squash"]] (:merged @state)))
          (is (= (:head p) (git/resolve-commit remote "refs/heads/main")))
          (is (= {:pr 12 :state :merged :issue 7 :opened? true :plugin-changed? false
                  :review {:verdict "comment" :findings 1 :head (:revision (first (:checks p)))}
                  :findings {:selected 1 :severities ["high" "medium"]
                             :addressed [{:number 1 :severity "high" :file "a.txt" :status :fixed :note "Fixed it."}]}
                  :cost-usd 0.8M :costs {:work 0.5M :review 0.1M :address 0.2M}}
                 (select-keys p [:pr :state :issue :opened? :plugin-changed? :review :findings :cost-usd :costs])))
          (is (= [true true] (mapv :ok? (:checks p))))
          (is (= (:head p) (:revision (peek (:checks p)))) "the last check ran on the merged commit")
          (is (true? (get-in p [:cleanup :branch-deleted?])))
          (is (not (.exists (io/file wt))))
          (is (not (worktree/branch-exists? repo "issue-7-fix-7")))
          (is (= {:status :completed :merge? true :merge-method :squash :cost-usd 0.8M}
                 (select-keys result [:status :merge? :merge-method :cost-usd :batch]))))))))

(deftest a-failing-check-stops-only-its-branch-before-the-push
  (load!)
  (with-directory
    (fn [dir]
      (let [{:keys [remote worktrees] :as env} (setup! dir {7 "seven.txt" 8 "eight.txt"})
            state (atom {})
            events (atom [])
            check (fn [checkout]
                    (if (= "issue-7-fix-7" (branch-of checkout))
                      {:ok? false :failed [:bb-test] :skipped [] :steps {:bb-test {:ok? false}}}
                      passing))
            result (with-ship env state events {:check check}
                     #((v '-main) (assoc defaults :issues ["7,8"])))
            [seven eight] (:prs result)]
        (is (= {:state :failed :step :check :branch "issue-7-fix-7" :issue 7}
               (select-keys seven [:state :step :branch :issue])))
        (is (= :check-failed (get-in seven [:error :kind])))
        (is (= [{:ok? false :revision (git/resolve-commit (worktrees 7) "HEAD")
                 :counts {:passed 0 :failed 1 :skipped 0} :failed [:bb-test]}]
               (:checks seven)))
        (is (= "feat: Fix 7" (first (subjects (worktrees 7) "HEAD"))) "the commit is made and kept")
        (is (nil? (remote-head remote "issue-7-fix-7")) "nothing is pushed")
        (is (nil? (:pr seven)))
        (testing "the other branch goes on"
          (is (= {:state :ready :pr 12 :branch "issue-8-fix-8"} (select-keys eight [:state :pr :branch])))
          (is (= [[:check "issue-7-fix-7"] [:check "issue-8-fix-8"] :pr-list :pr-create]
                 (take 4 @events)))
          (is (not (contains? result :batch)) "one branch is no batch"))
        (is (= :failed (:status result)))))))

(deftest the-head-wait-gives-up-before-the-review
  (load!)
  (with-directory
    (fn [dir]
      (let [{:keys [worktrees] :as env} (setup! dir {7 "seven.txt"})
            state (atom {:lag 1000})
            events (atom [])
            result (with-redefs-fn {(var-of 'head-polls) 3}
                     #(with-ship env state events {} (fn [] ((v '-main) (assoc defaults :worktree [(worktrees 7)])))))
            p (first (:prs result))]
        (is (= {:state :failed :step :head :pr 12} (select-keys p [:state :step :pr])))
        (is (= :head-not-reported (get-in p [:error :kind])))
        (is (= 2 (count (filter #{:sleep} @events))))
        (is (not-any? #(and (vector? %) (= :review (first %))) @events))))))

(deftest a-batch-merges-in-order-and-catches-each-branch-up
  (load!)
  (with-directory
    (fn [dir]
      (let [{:keys [repo remote worktrees] :as env} (setup! dir {7 "seven.txt" 8 "eight.txt"})
            state (atom {})
            events (atom [])
            result (with-ship env state events {}
                     #((v '-main) (assoc defaults :issues ["7" "8"] :merge true)))
            [seven eight] (:prs result)
            batch-checks (filter #(and (vector? %) (= :check (first %)) (str/starts-with? (second %) "ship-batch-")) @events)]
        (testing "the batch merged both onto main, the check passed there, and its worktree is gone"
          (is (= {:prs [12 13] :ok? true :any-order? true :shared {}} (select-keys (:batch result) [:prs :ok? :any-order? :shared])))
          (is (:ok? (get-in result [:batch :check])))
          (is (= {"issue-7-fix-7" (:head seven) "issue-8-fix-8" (:revision (second (:checks eight)))}
                 (get-in result [:batch :heads]))
              "the commit of each branch the batch tested")
          (is (= 1 (count batch-checks)))
          (is (str/blank? (git/git repo "branch" "--list" "ship-batch-*")))
          (is (every? #(str/includes? (get-in @state [:prs % :body]) "in any order") [12 13])))
        (testing "both merged in order; the second first took in main after the first merged"
          (is (= [[12 "--squash"] [13 "--squash"]] (:merged @state)))
          (is (= [:merged :merged] (mapv :state [seven eight])))
          (is (= 2 (count (:checks seven))))
          (is (= 3 (count (:checks eight))) "the checks before and after review, and after taking in main")
          (is (= (:head eight) (git/resolve-commit remote "refs/heads/main")))
          (is (not= (:head eight) (:revision (second (:checks eight)))) "the second merged a commit it was not reviewed at")
          (testing "and each Result section names the check of the commit that merged, once"
            (doseq [[n p] [[12 seven] [13 eight]]
                    :let [body (get-in @state [:prs n :body])]]
              (is (str/includes? body (str "- Check passed on `" (subs (:head p) 0 7) "`:")) (str "#" n))
              (is (= 1 (count (re-seq #"<!-- cj ship: result -->" body))) (str "#" n))))
          (is (= "change for 7\n" (git/git remote "show" "refs/heads/main:seven.txt")))
          (is (= "change for 8\n" (git/git remote "show" "refs/heads/main:eight.txt")))
          (is (not-any? #(.exists (io/file (worktrees %))) [7 8])))))))

(defn- gated
  "Two branches, 7 and 8, shipped with --merge in a durable run under dir,
  where the address turn declines #12's finding with a reason and fixes #13's.
  Returns the setup with :run, which runs or resumes it."
  [dir]
  (let [{:keys [repo] :as env} (setup! dir {7 "seven.txt" 8 "eight.txt"})
        state (atom {})
        events (atom [])
        options {:name "ship" :id "ship-test" :root (str dir "/runs-root")}
        declining (fn [packet {:keys [pr] :as args}]
                    (if (= 12 pr)
                      {:status :completed :findings {:selected 1 :total 1 :severities ["high" "medium"]}
                       :addressed [{:number 1 :finding (first (get-in packet [:review "findings"])) :status :declined
                                    :note "Renaming it would break the public API."}]
                       :summary "Declined." :cost-usd 0.2M}
                      ((fixing repo state) packet args)))]
    (assoc env :state state :events events :options options
           :run #(with-ship env state events {:address declining}
                   (fn []
                     (durable/run! options
                                   (fn [ctx]
                                     (with-bindings {#'runs/*context* ctx #'clajent.cli.runs/*id* "ship-test"}
                                       ((v '-main) (assoc defaults :issues ["7,8"] :merge true))))))))))

(deftest a-decision-gate-holds-one-pull-request-while-another-merges
  (load!)
  (with-directory
    (fn [dir]
      (let [{:keys [remote worktrees state events options run]} (gated dir)
            first-run (run)]
        (testing "the run waits at the gate of the pull request with a choice, and the other merged"
          (is (= :waiting (:status first-run)))
          (is (= [:pr-12] (:gate first-run)))
          (is (= [[13 "--squash"]] (:merged @state)))
          (is (= "OPEN" (get-in @state [:prs 12 :state])))
          (is (true? (get-in @state [:prs 12 :draft?])) "a held pull request stays a draft")
          (is (false? (get-in @state [:prs 13 :draft?])))
          (let [{:keys [choices data message]} (get-in first-run [:gates [:pr-12]])]
            (is (= ["merge" "hold"] choices))
            (is (= "merge" (:recommendation data)))
            (is (= [{:kind :declined-finding :finding 1 :severity "high" :file "a.txt" :summary "Fix a"
                     :reason "Renaming it would break the public API." :recommendation "merge"}]
                   (:decisions data)))
            (is (str/includes? message "PR #12 (issue-7-fix-7) has 1 choice for a person")))
          (is (str/includes? (get-in @state [:prs 12 :body])
                             "- Waiting on a person:\n  - Finding 1 [high] `a.txt` was declined: Renaming it would break the public API.")))
        (testing "answered merge, a resume marks it ready and merges it after taking in main, without running anything else again"
          (is (true? (durable/respond! options [:pr-12] "merge")))
          (reset! events [])
          (let [second-run (run)
                [twelve thirteen] (get-in second-run [:value :prs])]
            (is (= :completed (:status second-run)))
            (is (= [[13 "--squash"] [12 "--squash"]] (:merged @state)))
            (is (false? (get-in @state [:prs 12 :draft?])))
            (is (= {:state :merged :decision "merge"} (select-keys twelve [:state :decision])))
            (is (= :merged (:state thirteen)))
            (is (= [[:check "issue-7-fix-7"]] (filterv vector? @events)) "only the check after taking in main")
            (is (= (:head twelve) (git/resolve-commit remote "refs/heads/main")))
            (is (not (.exists (io/file (worktrees 7)))))))))))

(deftest a-branch-that-moves-during-a-gate-is-not-taken-as-batch-tested
  (load!)
  (with-directory
    (fn [dir]
      (let [{:keys [remote worktrees state options run]} (gated dir)
            first-run (run)
            wt (worktrees 7)
            ;; A held branch is not touched after the batch, so its HEAD is what the batch tested.
            tested (git/resolve-commit wt "HEAD")]
        (is (= :waiting (:status first-run)))
        (testing "while the run waits, the held branch gains a commit"
          (write! wt "later.txt" "later\n")
          (git/git wt "add" "later.txt")
          (git/git wt "commit" "-q" "-m" "feat: a later change"))
        (durable/respond! options [:pr-12] "merge")
        (let [later (git/resolve-commit wt "HEAD")
              second-run (run)
              twelve (first (get-in second-run [:value :prs]))]
          (is (= :completed (:status second-run)))
          (is (= :blocked (:state twelve)))
          (is (= [{:kind :batch-stale :tested tested :commits [later]}] (:blockers twelve))
              "its catch-up check passed, but the batch never tested the new commit")
          (is (= [[13 "--squash"]] (:merged @state)) "only the other pull request merged")
          (is (= "OPEN" (get-in @state [:prs 12 :state])))
          (is (.exists (io/file wt))))))))

(deftest a-crash-right-after-the-catch-up-merge-resumes-to-the-merge
  (load!)
  (with-directory
    (fn [dir]
      (let [{:keys [remote worktrees] :as env} (setup! dir {7 "seven.txt" 8 "eight.txt"})
            state (atom {})
            events (atom [])
            crashed (atom false)
            options {:name "ship" :id "ship-crash" :root (str dir "/runs-root")}
            ;; The catch-up check comes right after the catch-up merge: the host dies there, once.
            check (fn [checkout]
                    (when (and (= "issue-8-fix-8" (branch-of checkout))
                               (str/starts-with? (git/git checkout "log" "-1" "--format=%s") "Merge")
                               (compare-and-set! crashed false true))
                      (throw (RuntimeException. "The host died")))
                    passing)
            run #(with-ship env state events {:check check}
                   (fn []
                     (durable/run! options
                                   (fn [ctx]
                                     (with-bindings {#'runs/*context* ctx #'clajent.cli.runs/*id* "ship-crash"}
                                       ((v '-main) (assoc defaults :issues ["7,8"] :merge true)))))))
            first-run (run)
            wt (worktrees 8)
            merged-locally (git/resolve-commit wt "HEAD")]
        (testing "the first attempt stops after merging main into the second branch, before its check and push"
          (is (true? @crashed))
          (is (= :failed (:status first-run)))
          (is (= [[12 "--squash"]] (:merged @state)))
          (is (= 3 (count (str/split (str/trim (git/git wt "rev-list" "--parents" "-n1" "HEAD")) #" ")))
              "HEAD is the merge of main")
          (is (not= merged-locally (remote-head remote "issue-8-fix-8"))))
        (testing "the resume checks the merge commit, pushes it and merges"
          (reset! events [])
          (let [second-run (run)
                thirteen (second (get-in second-run [:value :prs]))]
            (is (= :completed (:status second-run)))
            (is (= [[12 "--squash"] [13 "--squash"]] (:merged @state)))
            (is (= {:state :merged :head merged-locally} (select-keys thirteen [:state :head])))
            (is (= [[:check "issue-8-fix-8"]] (filterv vector? @events)))
            (is (= merged-locally (:revision (peek (:checks thirteen)))))
            (is (= merged-locally (git/resolve-commit remote "refs/heads/main")))))))))

(deftest a-failed-check-fails-the-durable-run-and-cj-resume-runs-it-again
  (load!)
  (with-directory
    (fn [dir]
      (let [{:keys [repo remote worktrees] :as env} (setup! dir {7 "seven.txt" 8 "eight.txt"})
            state (atom {})
            events (atom [])
            root (str dir "/no-runs")
            ;; Issue 7's check fails until its branch has fixed.txt.
            check (fn [checkout]
                    (if (and (str/starts-with? (branch-of checkout) "issue-7-")
                             (not (.exists (io/file checkout "fixed.txt"))))
                      {:ok? false :failed [:bb-test] :skipped [] :steps {:bb-test {:ok? false}}}
                      passing))
            ;; cj itself, through dispatch; the recipe is the one loaded here, with its doubles.
            cj (fn [& args]
                 (with-ship env state events {:check check}
                   #(with-redefs-fn {#'recipes/load-recipe! (fn [_] nil)}
                      (fn [] (apply cj! repo args)))))
            first-run (cj "run" "ship" "--issues" "7,8" "--merge" "--durable")
            id (second (re-find #"(?m)^cj: durable run (\S+)$" (:err first-run)))
            printed (edn/read-string (:out first-run))
            [seven eight] (get-in printed [:result :prs])]
        (testing "the run ends failed, not completed, and prints what it did"
          (is (= 1 (:status first-run)))
          (is (= :failed (:status (durable/status {:root root :id id}))))
          (is (= {:id id :recipe "ship" :status :failed :hint (str "cj resume " id)}
                 (select-keys printed [:id :recipe :status :hint])))
          (is (str/includes? (:error printed) "1 branch failed"))
          (is (= :failed (get-in printed [:result :status])))
          (is (= {:state :failed :step :check} (select-keys seven [:state :step])))
          (is (= :merged (:state eight)))
          (is (= [[12 "--squash"]] (:merged @state))))
        (testing "with the fix committed in its worktree, cj resume runs the failed check again and ships it"
          (write! (worktrees 7) "fixed.txt" "fixed\n")
          (git/git (worktrees 7) "add" "fixed.txt")
          (git/git (worktrees 7) "commit" "-q" "-m" "fix: make the check pass")
          (reset! events [])
          (let [second-run (cj "resume" id)
                result (edn/read-string (:out second-run))
                [seven eight] (:prs result)]
            (is (= 0 (:status second-run)))
            (is (= :completed (:status (durable/status {:root root :id id}))))
            (is (= {:status :completed :batch-prs [13 12]}
                   {:status (:status result) :batch-prs (get-in result [:batch :prs])})
                "a new batch, with the branch that failed before")
            (is (= [:merged :merged] (mapv :state [seven eight])))
            (is (= [[12 "--squash"] [13 "--squash"]] (:merged @state)))
            (is (= [[:check "issue-7-fix-7"] [:review 13] [:address 13] [:check "issue-7-fix-7"]]
                   (filterv #(and (vector? %) (not (str/starts-with? (str (second %)) "ship-batch-")))
                            (take-while #(not= :pr-view-body+isDraft %) @events)))
                "the merged branch's steps are not run again")
            (is (= "fixed\n" (git/git remote "show" "refs/heads/main:fixed.txt")))
            (is (not (.exists (io/file (worktrees 7)))))))))))

(deftest a-merge-github-does-not-report-keeps-the-worktree
  (load!)
  (with-directory
    (fn [dir]
      (let [{:keys [repo remote worktrees] :as env} (setup! dir {7 "seven.txt"})
            wt (worktrees 7)
            state (atom {:queue? true})
            events (atom [])
            main (git/resolve-commit remote "refs/heads/main")
            result (with-redefs-fn {(var-of 'merge-polls) 3}
                     #(with-ship env state events {} (fn [] ((v '-main) (assoc defaults :worktree [wt] :merge true)))))
            p (first (:prs result))]
        (is (= [12] (:queued @state)) "gh pr merge exited 0 and left the pull request open")
        (is (= [:pr-merge :pr-view-state :sleep :pr-view-state :sleep :pr-view-state] (take-last 6 @events)))
        (is (= :queued (:state p)))
        (is (= (git/resolve-commit wt "HEAD") (:head p)))
        (is (not (contains? p :cleanup)))
        (is (.exists (io/file wt)))
        (is (worktree/branch-exists? repo "issue-7-fix-7"))
        (is (= main (git/resolve-commit remote "refs/heads/main")))
        (is (= :completed (:status result)))))))

(deftest without-merge-a-choice-keeps-the-pull-request-a-draft
  (load!)
  (with-directory
    (fn [dir]
      (let [{:keys [worktrees] :as env} (setup! dir {7 "seven.txt"})
            state (atom {})
            events (atom [])
            result (with-ship env state events {:address declining}
                     #((v '-main) (assoc defaults :worktree [(worktrees 7)])))
            p (first (:prs result))]
        (is (= :held (:state p)))
        (is (not (contains? p :gate)))
        (is (true? (get-in @state [:prs 12 :draft?])))
        (is (not-any? #{:pr-ready} @events))
        (is (str/includes? (get-in @state [:prs 12 :body]) "- Waiting on a person:"))
        (is (= [{:pr 12 :choices 1}] (:waiting result)))))))

(deftest a-held-pull-request-that-is-ready-is-made-a-draft-again
  (load!)
  (with-directory
    (fn [dir]
      (let [{:keys [worktrees] :as env} (setup! dir {7 "seven.txt"})
            ;; An earlier run marked it ready; this run's address turn declines its finding.
            state (atom {:prs {12 {:branch "issue-7-fix-7" :state "OPEN" :draft? false :body "Plan."}}})
            events (atom [])
            result (with-ship env state events {:address declining}
                     #((v '-main) (assoc defaults :worktree [(worktrees 7)])))
            p (first (:prs result))]
        (is (= {:state :held :pr 12 :opened? false} (select-keys p [:state :pr :opened?])))
        (is (not-any? #{:pr-create} @events))
        (is (= [["pr" "ready" "12" "--undo"]] (filterv #(= ["pr" "ready"] (take 2 %)) (:calls @state))))
        (is (true? (get-in @state [:prs 12 :draft?])))
        (is (str/starts-with? (get-in @state [:prs 12 :body]) "Plan.\n\n<!-- cj ship: result -->\n## Result\n"))))))

(deftest github-checks-that-fail-or-stay-pending-block-the-merge
  (load!)
  (doseq [[label ci kind reads] [["a failing check" [["pass" "fail"]] :ci-failing 1]
                                 ["a check still pending after the last read" [["pending"]] :ci-pending 3]]]
    (testing label
      (with-directory
        (fn [dir]
          (let [{:keys [remote worktrees] :as env} (setup! dir {7 "seven.txt"})
                state (atom {:ci ci})
                events (atom [])
                main (git/resolve-commit remote "refs/heads/main")
                result (with-redefs-fn {(var-of 'ci-polls) 3}
                         #(with-ship env state events {}
                            (fn [] ((v '-main) (assoc defaults :worktree [(worktrees 7)] :merge true)))))
                p (first (:prs result))]
            (is (= :blocked (:state p)))
            (is (= [kind] (mapv :kind (:blockers p))))
            (is (= reads (count (filter #{:pr-checks} @events))))
            (is (= (dec reads) (count (filter #{:sleep} (drop-while #(not= :pr-checks %) @events)))))
            (is (not-any? #{:pr-merge} @events))
            (is (nil? (:merged @state)))
            (is (= main (git/resolve-commit remote "refs/heads/main")))
            (is (.exists (io/file (worktrees 7))))
            (when (= :ci-failing kind)
              (is (= {:pass 1 :fail 1 :pending 0 :skipping 0 :cancel 0} (get-in p [:blockers 0 :counts])))))))))
  (testing "checks that pass while ship waits on them let it merge"
    (with-directory
      (fn [dir]
        (let [{:keys [worktrees] :as env} (setup! dir {7 "seven.txt"})
              state (atom {:ci [["pending"] ["pass" "pending"] ["pass" "pass"]]})
              events (atom [])
              result (with-ship env state events {}
                       #((v '-main) (assoc defaults :worktree [(worktrees 7)] :merge true)))]
          (is (= :merged (get-in result [:prs 0 :state])))
          (is (= [:pr-checks :sleep :pr-checks :sleep :pr-checks :pr-merge]
                 (filterv #{:pr-checks :sleep :pr-merge} (drop-while #(not= :pr-checks %) @events))))
          (is (= [[12 "--squash"]] (:merged @state))))))))

(deftest a-failed-batch-fails-the-durable-run-and-cj-resume-runs-it-again
  (load!)
  (with-directory
    (fn [dir]
      (let [env (setup! dir {7 "seven.txt" 8 "eight.txt"})
            state (atom {})
            events (atom [])
            failed-once (atom false)
            ;; The batch's check fails once, as a flaky one does.
            check (fn [checkout]
                    (if (and (str/starts-with? (branch-of checkout) "ship-batch-")
                             (compare-and-set! failed-once false true))
                      {:ok? false :failed [:bb-test] :skipped [] :steps {:bb-test {:ok? false}}}
                      passing))
            run (durable-run env state events {:check check} "ship-batch" {:issues ["7,8"] :merge true})
            first-run (run)
            batch? #(str/starts-with? (str %) "ship-batch-")]
        (testing "the run fails, each branch stops at the batch, and its pull request stays a draft"
          (is (= :failed (:status first-run)))
          (is (= [[:failed :batch :batch-failed] [:failed :batch :batch-failed]]
                 (mapv (juxt :state :step (comp :kind :error)) (get-in first-run [:error :data :cj/result :prs]))))
          (is (= :failed (get-in first-run [:error :data :cj/result :status])))
          (is (nil? (:merged @state)))
          (is (not-any? #{:pr-ready} @events))
          (doseq [n [12 13]]
            (is (true? (get-in @state [:prs n :draft?])))
            (is (str/includes? (get-in @state [:prs n :body]) "but the check failed there: Check failed on"))))
        (testing "cj resume runs the batch again, and nothing before it, then marks both ready and merges them"
          (reset! events [])
          (let [second-run (run)]
            (is (= :completed (:status second-run)))
            (is (true? (get-in second-run [:value :batch :ok?])))
            (is (= [:batch "issue-8-fix-8"] (mapv #(if (batch? (second %)) :batch (second %)) (filterv vector? @events)))
                "the batch's check, then the second branch's after it takes in the first")
            (is (= [[12 "--squash"] [13 "--squash"]] (:merged @state)))
            (doseq [n [12 13]]
              (is (str/includes? (get-in @state [:prs n :body]) "in any order; the check passed on all of them")))))))))

(deftest a-fix-committed-after-a-failed-batch-is-what-the-batch-tests-on-resume
  (load!)
  (with-directory
    (fn [dir]
      (let [{:keys [worktrees remote] :as env} (setup! dir {7 "seven.txt" 8 "eight.txt"})
            state (atom {})
            events (atom [])
            ;; The batch passes only once a fix is committed on issue-7's branch.
            check (fn [checkout]
                    (if (and (str/starts-with? (branch-of checkout) "ship-batch-")
                             (not (.exists (io/file checkout "fixed.txt"))))
                      {:ok? false :failed [:bb-test] :skipped [] :steps {:bb-test {:ok? false}}}
                      passing))
            run (durable-run env state events {:check check} "ship-fix" {:issues ["7,8"] :merge true})
            first-run (run)
            wt (worktrees 7)]
        (is (= :failed (:status first-run)))
        (testing "an uncommitted fix fails its branch instead of being tested"
          (write! wt "fixed.txt" "fixed\n")
          (reset! events [])
          (let [second-run (run)
                prs (get-in second-run [:error :data :cj/result :prs])]
            (is (= :failed (:status second-run)))
            (is (= [:failed :dirty-worktree ["fixed.txt"]]
                   ((juxt :state (comp :kind :error) (comp :paths :error)) (first prs))))
            (is (= [[13 "--squash"]] (:merged @state)) "the other branch goes on, alone and without a batch")))
        (testing "a committed fix is checked, pushed and tested by the batch, then its pull request merges"
          (git/git wt "add" "fixed.txt")
          (git/git wt "commit" "-q" "-m" "fix: the batch")
          (reset! events [])
          (let [fix (git/resolve-commit wt "HEAD")
                third-run (run)]
            (is (= :completed (:status third-run)))
            (is (= fix (get-in third-run [:value :batch :heads "issue-7-fix-7"])))
            (is (true? (get-in third-run [:value :batch :ok?])))
            (is (= [:check "issue-7-fix-7"] (first (filterv vector? @events))) "the moved branch is checked first")
            (is (some? (git/git remote "merge-base" "--is-ancestor" fix "refs/heads/main")) "and merged")
            (is (= [[13 "--squash"] [12 "--squash"]] (:merged @state)))
            (is (str/includes? (git/git remote "show" "refs/heads/main:fixed.txt") "fixed"))))))))

(deftest a-dirty-worktree-blocks-the-merge
  (load!)
  (with-directory
    (fn [dir]
      (let [{:keys [worktrees] :as env} (setup! dir {7 "seven.txt"})
            wt (worktrees 7)
            state (atom {})
            events (atom [])
            checks (atom 0)
            ;; The second check leaves a stray file behind, after which the branch is pushed as it was.
            check (fn [checkout]
                    (when (= 2 (swap! checks inc)) (spit (io/file checkout "stray.txt") "stray\n"))
                    passing)
            result (with-ship env state events {:check check}
                     #((v '-main) (assoc defaults :worktree [wt] :merge true)))
            p (first (:prs result))]
        (is (= :blocked (:state p)))
        (is (= [{:kind :dirty-worktree :paths ["stray.txt"]}] (:blockers p)))
        (is (= 2 @checks) "no check runs on the dirty worktree")
        (is (nil? (:merged @state)))
        (is (not-any? #{:pr-merge} @events))
        (is (.exists (io/file wt "stray.txt")))))))

(deftest an-interrupted-address-turn-continues-on-resume
  (load!)
  (with-directory
    (fn [dir]
      (let [{:keys [remote worktrees] :as env} (setup! dir {7 "seven.txt"})
            wt (worktrees 7)
            state (atom {})
            events (atom [])
            resumed (atom [])
            ;; The first turn edits a file and stops at a usage limit; the second continues its session.
            address (fn [packet {:keys [pr resume]}]
                      (let [f (io/file wt "fix-12.txt")
                            found (first (get-in packet [:review "findings"]))
                            selection {:selected 1 :total 1 :severities ["high" "medium"]}]
                        (if-not resume
                          (do (spit f "partial\n")
                              {:pr pr :status :interrupted :provider :claude :tier :default
                               :session {:provider :claude :id "s-1"}
                               :error {:kind :usage-limit :resets-at "2026-10-31T20:00:00Z"}
                               :findings selection
                               :addressed [{:number 1 :finding found :status :not-attempted :note ""}]
                               :warnings ["The turn left partial, unchecked edits."] :cost-usd 0.1M})
                          (do (swap! resumed conj [(:session resume) (slurp f)])
                              (spit f "rest\n" :append true)
                              {:pr pr :status :completed :provider :claude :tier :default :findings selection
                               :addressed [{:number 1 :finding found :status :fixed :note "Fixed it."}]
                               :summary "Fixed." :cost-usd 0.2M}))))
            run (durable-run env state events {:address address} "ship-limit" {:worktree [wt] :merge true})
            first-run (run)
            pushed (remote-head remote "issue-7-fix-7")]
        (testing "the run fails at the address step and keeps the turn's edits, uncommitted"
          (is (= :failed (:status first-run)))
          (let [p (first (get-in first-run [:error :data :cj/result :prs]))]
            (is (= {:state :failed :step :address} (select-keys p [:state :step])))
            (is (= {:kind :address-interrupted :error {:kind :usage-limit :resets-at "2026-10-31T20:00:00Z"}}
                   (select-keys (:error p) [:kind :error])))
            (is (str/includes? (get-in p [:error :hint]) "cj resume ship-limit continues the turn"))
            (is (= [:not-attempted] (mapv :status (get-in p [:findings :addressed])))))
          (is (= "?? fix-12.txt" (str/trim (git/git wt "status" "--porcelain"))))
          (is (= (git/resolve-commit wt "HEAD") pushed))
          (is (nil? (:merged @state))))
        (testing "cj resume continues the turn's session on its edits, then commits, checks and merges"
          (reset! events [])
          (let [second-run (run)
                p (first (get-in second-run [:value :prs]))]
            (is (= :completed (:status second-run)))
            (is (= [[{:provider :claude :id "s-1"} "partial\n"]] @resumed))
            (is (= [[:address 12] [:check "issue-7-fix-7"]] (filterv vector? @events)) "no second review")
            (is (= :merged (:state p)))
            (is (= [:fixed] (mapv :status (get-in p [:findings :addressed]))))
            (is (= 0.3M (get-in p [:costs :address])) "both turns' cost")
            (is (= "partial\nrest\n" (git/git remote "show" "refs/heads/main:fix-12.txt")))))))))

(deftest the-pull-request-is-the-remote-repositorys-into-the-base
  (load!)
  (with-directory
    (fn [dir]
      (let [{:keys [repo] :as env} (setup! dir {})
            find-or-open (v 'find-or-open-pr!)
            opts {:remote "origin" :base "main"}
            events (atom [])
            open! #(find-or-open repo opts "issue-7-fix-7" "Fix 7" "Body.")]
        (testing "a fork's branch of the same name and a pull request into another base are not it"
          (let [state (atom {:prs {12 {:branch "issue-7-fix-7" :head-repo "fork/r" :state "OPEN" :draft? true}
                                   13 {:branch "issue-7-fix-7" :base "develop" :state "OPEN" :draft? true}}})]
            (is (= {:number 14 :url (url 14) :opened? true} (with-ship env state events {} open!)))
            (is (= "main" (get-in @state [:prs 14 :base])))))
        (testing "the open one from the remote's repository into the base is"
          (let [state (atom {:prs {12 {:branch "issue-7-fix-7" :head-repo "fork/r" :state "OPEN" :draft? true}
                                   13 {:branch "issue-7-fix-7" :head-repo "O/R" :base "main" :state "OPEN" :draft? true}}})]
            (reset! events [])
            (is (= {:number 13 :url (url 13) :opened? false} (with-ship env state events {} open!)))
            (is (= [:pr-list] @events))))
        (testing "a remote whose URL names no GitHub repository is refused"
          (is (= :unknown-head-repository
                 (:kind (error-data #(with-ship env (atom {}) events {}
                                       (fn [] (with-redefs-fn {(var-of 'remote-repository) (constantly nil)} open!))))))))
        (testing "the remote's repository comes from its URL"
          (git/git repo "remote" "add" "upstream" "git@github.com:O/R.git")
          (is (= "github.com/o/r" ((v 'remote-repository) repo "upstream"))))))))
