(ns clajent.cli-ship-test
  (:require [clajent.cli-support :refer [fake-issue-view in-dir issues-repo!]]
            [clajent.cli.config :as config]
            [clajent.cli.recipes :as recipes]
            [clajent.cli.runs :as runs]
            [clajent.cli.skills :as skills]
            [clajent.durable :as durable]
            [clajent.gh]
            [clajent.git :as git]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clajent.worktree :as worktree]
            [clojure.data.json :as json]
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
  "A gh double over the bare remote. Pull requests are (:prs @state) by
  number, from 12 on. A pull request's head is its branch on the remote,
  reported (:lag @state) reads late after each push. pr merge moves the
  remote's main to the head, which must include main."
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
    (fn [args _]
      (let [[cmd sub item] args
            n (some-> item parse-long)
            fields (some-> (flag args "--json") (str/split #","))]
        (swap! events conj (keyword (str cmd "-" sub (when (= "view" sub) (str "-" (str/join "+" fields))))))
        (case [cmd sub]
          ["pr" "list"] (let [b (flag args "--head")]
                          (out (vec (for [[n p] (sort (:prs @state))
                                          :when (and (= b (:branch p)) (= "OPEN" (:state p)))]
                                      {"number" n "url" (url n) "headRefName" b "isDraft" (:draft? p)}))))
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
          ["pr" "ready"] (do (swap! state assoc-in [:prs n :draft?] false) done)
          ["pr" "merge"] (let [sha (flag args "--match-head-commit")]
                           (when-not (= sha (remote-head remote (get-in @state [:prs n :branch])))
                             (throw (ex-info "The head moved" {:kind :command-failed})))
                           (git/git remote "merge-base" "--is-ancestor" "refs/heads/main" sha)
                           (git/git remote "update-ref" "refs/heads/main" sha)
                           (swap! state #(-> % (assoc-in [:prs n :state] "MERGED")
                                             (update :merged (fnil conj []) [n (nth args 3)])))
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

(defn- with-ship
  "Call f in repo with gh, the check, the review and address turns and the
  head wait's sleep replaced by doubles that log to events."
  [{:keys [dir repo remote]} state events {:keys [check address]} f]
  (with-redefs-fn {#'config/user-file (constantly (io/file dir "no-user" "cj.edn"))
                   #'skills/config-dir (constantly (io/file dir "no-user"))
                   #'clajent.gh/issue-view fake-issue-view
                   #'clajent.gh/run (fake-gh remote state events)
                   #'runs/default-root (constantly (str dir "/no-runs"))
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
                :batch {:ok? true} :decisions [{:kind :turn-choice}] :decision "merge"}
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
        (is (= [:decision-open] (kinds (assoc ok :decision nil))))
        (is (= [:decision-open] (kinds (assoc ok :decision "hold"))))
        (is (= [:merge-conflict :behind-main]
               (kinds (assoc ok :problem :merge-conflict :paths ["a"] :includes-main? false))))))
    (testing "outside a durable run a choice holds the pull request, with no gate"
      (let [held ((v 'land-branch!) "/nowhere" {} nil {:pr {:number 12} :decisions [{:kind :turn-choice}]})]
        (is (= :held (:state held)))
        (is (not (contains? held :gate)))))))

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
    (testing "the section replaces the one an earlier run wrote"
      (let [once (with-result "## Summary\n\nPlan." section)]
        (is (str/starts-with? once "## Summary\n\nPlan.\n\n<!-- cj ship: result -->\n## Result\n"))
        (is (= "## Summary\n\nPlan.\n\n<!-- cj ship: result -->\n## Result\n\nNew.\n"
               (with-result once "## Result\n\nNew.")))))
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
      (let [{:keys [repo worktrees] :as env} (setup! dir {7 "seven.txt" 8 "eight.txt"})
            targets (v 'targets)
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
                 (targets repo ["../repo.worktrees/issue-8-fix-8"] [7]))))
        (testing "what ship cannot work on is refused"
          (is (= :invalid-input (:kind (error-data #(targets repo [] [])))))
          (is (= :invalid-input (:kind (error-data #(targets repo [repo] [])))) "the main checkout")
          (is (= :invalid-input (:kind (error-data #(targets repo [(worktrees 7)] [7])))) "given twice")
          (is (= :worktree-not-found (:kind (error-data #(targets repo [(str dir "/elsewhere")] [])))))
          (is (= :worktree-not-found (:kind (error-data #(targets repo [] [9]))))))
        (testing "a worktree a live process claims, as a running turn does, is refused"
          (worktree/claim! repo (worktrees 7) {:what "work-issue 7"})
          (is (= :worktree-claimed (:kind (error-data #(targets repo [(worktrees 7)] [])))))
          (worktree/release! repo (worktrees 7)))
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
                     #((v '-main) (assoc defaults :worktree [wt] :result work :merge true)))
            p (first (:prs result))]
        (testing "the steps run in order, and each review starts only once GitHub reports the pushed head"
          (is (= [[:check "issue-7-fix-7"]
                  :pr-list :pr-create
                  :pr-view-headRefOid :sleep :pr-view-headRefOid :sleep :pr-view-headRefOid
                  [:review 12] [:address 12]
                  [:check "issue-7-fix-7"]
                  :pr-view-headRefOid :sleep :pr-view-headRefOid :sleep :pr-view-headRefOid
                  :pr-view-body+isDraft :pr-edit :pr-ready
                  :pr-view-state+headRefOid :pr-view-state+headRefOid :pr-merge]
                 @events)))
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
          (is (= 1 (count batch-checks)))
          (is (str/blank? (git/git repo "branch" "--list" "ship-batch-*")))
          (is (every? #(str/includes? (get-in @state [:prs % :body]) "in any order") [12 13])))
        (testing "both merged in order; the second first took in main after the first merged"
          (is (= [[12 "--squash"] [13 "--squash"]] (:merged @state)))
          (is (= [:merged :merged] (mapv :state [seven eight])))
          (is (= 2 (count (:checks seven))))
          (is (= 3 (count (:checks eight))) "the checks before and after review, and after taking in main")
          (is (= (:head eight) (git/resolve-commit remote "refs/heads/main")))
          (is (= "change for 7\n" (git/git remote "show" "refs/heads/main:seven.txt")))
          (is (= "change for 8\n" (git/git remote "show" "refs/heads/main:eight.txt")))
          (is (not-any? #(.exists (io/file (worktrees %))) [7 8])))))))

(deftest a-decision-gate-holds-one-pull-request-while-another-merges
  (load!)
  (with-directory
    (fn [dir]
      (let [{:keys [repo remote worktrees] :as env} (setup! dir {7 "seven.txt" 8 "eight.txt"})
            state (atom {})
            events (atom [])
            root (str dir "/runs-root")
            options {:name "ship" :id "ship-test" :root root}
            declining (fn [packet {:keys [pr] :as args}]
                        (if (= 12 pr)
                          {:status :completed :findings {:selected 1 :total 1 :severities ["high" "medium"]}
                           :addressed [{:number 1 :finding (first (get-in packet [:review "findings"])) :status :declined
                                        :note "Renaming it would break the public API."}]
                           :summary "Declined." :cost-usd 0.2M}
                          ((fixing repo state) packet args)))
            run #(with-ship env state events {:address declining}
                   (fn []
                     (durable/run! options
                                   (fn [ctx]
                                     (with-bindings {#'runs/*context* ctx #'clajent.cli.runs/*id* "ship-test"}
                                       ((v '-main) (assoc defaults :issues ["7,8"] :merge true)))))))
            first-run (run)]
        (testing "the run waits at the gate of the pull request with a choice, and the other merged"
          (is (= :waiting (:status first-run)))
          (is (= [:pr-12] (:gate first-run)))
          (is (= [[13 "--squash"]] (:merged @state)))
          (is (= "OPEN" (get-in @state [:prs 12 :state])))
          (let [{:keys [choices data message]} (get-in first-run [:gates [:pr-12]])]
            (is (= ["merge" "hold"] choices))
            (is (= "merge" (:recommendation data)))
            (is (= [{:kind :declined-finding :finding 1 :severity "high" :file "a.txt" :summary "Fix a"
                     :reason "Renaming it would break the public API." :recommendation "merge"}]
                   (:decisions data)))
            (is (str/includes? message "PR #12 (issue-7-fix-7) has 1 choice for a person")))
          (is (str/includes? (get-in @state [:prs 12 :body])
                             "- Waiting on a person:\n  - Finding 1 [high] `a.txt` was declined: Renaming it would break the public API.")))
        (testing "answered merge, a resume merges it after taking in main, without running anything else again"
          (is (true? (durable/respond! options [:pr-12] "merge")))
          (reset! events [])
          (let [second-run (run)
                [twelve thirteen] (get-in second-run [:value :prs])]
            (is (= :completed (:status second-run)))
            (is (= [[13 "--squash"] [12 "--squash"]] (:merged @state)))
            (is (= {:state :merged :decision "merge"} (select-keys twelve [:state :decision])))
            (is (= :merged (:state thirteen)))
            (is (= [[:check "issue-7-fix-7"]] (filterv vector? @events)) "only the check after taking in main")
            (is (= (:head twelve) (git/resolve-commit remote "refs/heads/main")))
            (is (not (.exists (io/file (worktrees 7)))))))))))
