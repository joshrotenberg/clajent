(ns clajent.cli-dash-test
  (:require [clajent.cli-support :refer [issues-repo!]]
            [clajent.cli.dash :as dash]
            [clajent.cli.recall :as recall]
            [clajent.gh :as gh]
            [clajent.git :as git]
            [clajent.http :as http]
            [clajent.internal.liveness :as liveness]
            [clajent.recall-index-test :refer [pod-binary]]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clajent.worktree :as worktree]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import (java.io BufferedReader InputStreamReader)
           (java.net Socket)
           (java.time Instant)))

;;;; Fixture state

(def ^:private dead-owner
  "This process's pid with a start it did not have: a process that is gone."
  {:pid (:pid (liveness/current)) :started "2000-01-01T00:00:00Z"})

(defn- ago [ms] (str (.minusMillis (Instant/now) ms)))

(def ^:private hour (* 60 60 1000))

(defn- journal!
  "Write the durable run id's journal under root: records, one EDN map a line."
  [root id & records]
  (let [f (io/file root id "journal.edn")]
    (io/make-parents f)
    (spit f (str/join (map #(str (pr-str %) "\n") records)))))

(defn- attempt [id cwd args at owner]
  {:type :durable/attempt :id id :name "work-issues" :attempt 1 :run-id (str id "-run")
   :input {:recipe "work-issues" :args args :cwd cwd}
   :pid (:pid owner) :pid-started (:started owner) :at at})

(defn- receipts!
  "Write receipts as the receipt file root/NAME.edn."
  [root name & receipts]
  (let [f (io/file root (str name ".edn"))]
    (io/make-parents f)
    (spit f (str/join (map #(str (pr-str %) "\n") receipts)))))

(defn- receipt [turn kind owner at & [facts]]
  (merge {:cj/receipt kind :at at :recipe "work-issue" :run nil :turn-id turn :owner owner} facts))

(defn- fixture!
  "Durable runs, receipt files and a repository with a claimed worktree under
  dir, with owner a live process that is not this one. Returns the paths."
  [dir owner]
  (let [repo (issues-repo! dir)
        wt (:path (worktree/create! repo {:branch "issue-7"}))
        elsewhere (str dir "/elsewhere")
        runs (str dir "/runs")
        receipts (str dir "/receipts")
        live (liveness/current)]
    (.mkdirs (io/file elsewhere))
    (worktree/claim! repo wt {:what "work-issues 7"})
    (journal! runs "running" (attempt "running" repo ["--plan" "p.edn" "--budget-usd" "2"] (ago 60000) owner)
              {:type :step/started :path [:plan] :attempt 1 :at (ago 59000)}
              {:type :step/completed :path [:plan] :value {:plan-report {:wave 1 :waves 3}} :at (ago 58000)}
              {:type :step/started :path [[:issue 7]] :attempt 1 :at (ago 57000)}
              {:type :step/completed :path [[:issue 7]] :value {:issue 7 :cost-usd 0.25M} :at (ago 30000)}
              {:type :step/started :path [[:issue 7] 1] :attempt 1 :at (ago 20000)}
              {:type :step/completed :path [[:issue 7] 1] :value {:issue 7 :cost-usd 0.5} :at (ago 10000)}
              {:type :step/started :path [[:issue 8]] :attempt 1 :at (ago 5000)})
    (journal! runs "waiting" (attempt "waiting" wt [] (ago (* 48 hour)) dead-owner)
              {:type :gate/requested :path [:merge] :message "Merge?" :choices ["merge" "close"] :at (ago (* 48 hour))}
              {:type :durable/finished :status :waiting :gate [:merge] :run-id "w" :at (ago (* 48 hour))})
    (journal! runs "old" (attempt "old" elsewhere [] (ago (* 48 hour)) dead-owner)
              {:type :durable/finished :status :completed :value 1 :run-id "o" :at (ago (* 48 hour))})
    (journal! runs "crashed" (attempt "crashed" elsewhere [] (ago 120000) dead-owner)
              {:type :step/started :path [:plan] :attempt 1 :at (ago 119000)}
              {:type :step/completed :path [:plan] :value {} :at (ago 118000)}
              {:type :step/started :path [[:issue 9]] :attempt 1 :at (ago 110000)})
    (receipts! receipts "work-issue-live"
               (receipt "t-run" :start live (ago 90000) {:cwd wt :provider :claude :model "m"})
               (receipt "t-run" :status live (ago 30000) {:elapsed-ms 60000 :events 9 :last-event :tool-use}))
    (receipts! receipts "work-issue-done"
               (receipt "t-done" :start dead-owner (ago 600000) {:cwd repo :provider :codex :model nil})
               (receipt "t-done" :finish dead-owner (ago 500000) {:status :completed :duration-ms 100000})
               (receipt "t-old" :start dead-owner (ago (* 3 hour)) {:cwd repo :provider :codex})
               (receipt "t-old" :finish dead-owner (ago (* 2 hour)) {:status :completed :duration-ms 5}))
    (receipts! receipts "work-issue-gone"
               (receipt "t-gone" :start dead-owner (ago 400000) {:cwd (str dir "/repo.worktrees/removed") :provider :claude})
               (receipt "t-gone" :session dead-owner (ago 300000) {:session {:provider :claude :id "s"}}))
    (receipts! receipts "work-issue-crashed-long-ago"
               (receipt "t-stale" :start dead-owner (ago (* 3 hour)) {:cwd repo :provider :claude})
               (receipt "t-stale" :status dead-owner (ago (* 2 hour)) {:events 3 :last-event :tool-use}))
    {:repo repo :wt wt :elsewhere elsewhere :runs runs :receipts receipts}))

(defn- with-fixture
  "Call (f paths) with fixture! under a temporary directory and a live sleep
  process as the running durable run's owner."
  [f]
  (with-directory
    (fn [dir]
      (let [p (.start (ProcessBuilder. ^java.util.List ["sleep" "60"]))]
        (try (f (fixture! dir {:pid (.pid p) :started (liveness/started-at (.toHandle p))}))
             (finally (.destroy p)))))))

(def ^:private gh-rows
  [{"number" 12 "title" "fix: a" "url" "https://example.invalid/pull/12" "isDraft" true
    "author" {"login" "me" "is_bot" false} "headRefName" "issue-7" "reviewDecision" "" "updatedAt" "2026-10-30T00:00:00Z" "statusCheckRollup" []}
   {"number" 13 "title" "feat: b" "url" "https://example.invalid/pull/13" "isDraft" false
    "headRefName" "b" "reviewDecision" "CHANGES_REQUESTED" "updatedAt" "2026-10-30T00:00:00Z"
    "statusCheckRollup" [{"__typename" "CheckRun" "status" "COMPLETED" "conclusion" "SUCCESS"}
                         {"__typename" "CheckRun" "status" "IN_PROGRESS" "conclusion" ""}
                         {"__typename" "StatusContext" "state" "SUCCESS"}]}])

(defn- sources
  "Snapshot sources for the fixture paths, with gh and the recall index
  replaced, recording the projects each was asked about in calls."
  [{:keys [runs receipts elsewhere]} calls]
  {:runs-root runs :receipts-root receipts :projects [elsewhere] :cache (atom {})
   :open-prs (fn [project] (swap! calls update :prs (fnil conj []) project) (mapv dash/pr-summary gh-rows))
   :viewer (fn [_ host] (swap! calls update :viewer (fnil conj []) host) "me")
   :recent-sessions (fn [projects _]
                      (swap! calls update :sessions (fnil conj []) projects)
                      (zipmap projects (repeat [{:provider :claude :id "s1" :title "Fix it"
                                                 :last-event-at "2026-10-30T00:00:00Z"}])))})

(defn- wait-until [f]
  (loop [n 0]
    (or (f) (when (< n 200) (Thread/sleep 25) (recur (inc n))))))

(defn- owners-read?
  "Whether a project entry's pull requests have been read, and whose they are."
  [p]
  (and (:prs p) (every? #(contains? % :mine?) (:prs p))))

;;;; Arguments and settings

(deftest parse-args
  (is (= {:port 0 :projects [] :workspace? false} (dash/parse-args [])))
  (is (= {:port 7777 :projects ["a" "/b"] :workspace? true}
         (dash/parse-args ["--port" "7777" "--project" "a" "--workspace" "--project" "/b"])))
  (doseq [bad [["--port"] ["--port" "x"] ["--port" "70000"] ["--project"] ["--host" "0.0.0.0"] ["serve"]]]
    (is (= :invalid-input (:kind (error-data #(dash/parse-args bad)))) (pr-str bad))))

(deftest settings-come-from-the-users-cj-edn
  (is (= {:projects [] :workspace nil :pull-requests {:limit 10 :mine-only? false}} (dash/settings {} "/home/u")))
  (is (= {:projects ["/home/u/src/a" "/b"] :workspace "/home/u/Code/github.com" :pull-requests dash/pull-request-defaults}
         (dash/settings {:dash {:projects ["~/src/a" "/b"] :workspace true}} "/home/u")))
  (is (= "/w" (:workspace (dash/settings {:dash {:workspace "/w"}} "/home/u"))))
  (is (= {:limit 3 :mine-only? true}
         (:pull-requests (dash/settings {:dash {:pull-requests {:limit 3 :mine-only? true}}} "/home/u"))))
  (is (= {:limit 10 :mine-only? true} (:pull-requests (dash/settings {:dash {:pull-requests {:mine-only? true}}} "/home/u")))
      "what :pull-requests leaves out keeps its default")
  (is (= 50 dash/pr-read-limit))
  (doseq [n [1 50]]
    (is (= n (get-in (dash/settings {:dash {:pull-requests {:limit n}}} "/home/u") [:pull-requests :limit]))
        "a :limit from 1 to the number of pull requests read"))
  (doseq [bad [[] {:projects "a"} {:projects ["relative"]} {:workspace "relative"} {:workspace 1} {:other 1}
               {:pull-requests 3} {:pull-requests {:limit 0}} {:pull-requests {:limit 51}} {:pull-requests {:limit 101}}
               {:pull-requests {:limit 1.5}} {:pull-requests {:limit "10"}}
               {:pull-requests {:mine-only? "yes"}} {:pull-requests {:max 1}}]]
    (is (= :invalid-config (:kind (error-data #(dash/settings {:dash bad} "/home/u")))) (pr-str bad)))
  (is (str/includes? (ex-message (try (dash/settings {:dash {:pull-requests {:limit 51}}} "/home/u") (catch Exception e e)))
                     "an integer from 1 to 50")))

(deftest projects-come-from-flags-settings-and-the-workspace
  (with-directory
    (fn [dir]
      (doseq [repo ["ws/a/one" "ws/a/two" "ws/b/three"]] (.mkdirs (io/file dir repo ".git")))
      (.mkdirs (io/file dir "ws/a/plain"))
      (.mkdirs (io/file dir "here/sub"))
      (is (= [(str dir "/ws/a/one") (str dir "/ws/a/two") (str dir "/ws/b/three")]
             (dash/workspace-projects (str dir "/ws"))))
      (is (= [] (dash/workspace-projects (str dir "/missing"))))
      (let [cwd (str dir "/here")]
        (is (= [(str cwd "/sub") "/configured"]
               (dash/projects cwd {:projects ["sub"]} {:projects ["/configured"]} dir)))
        (is (= [(str dir "/ws/a/one") (str dir "/ws/a/two") (str dir "/ws/b/three")]
               (dash/projects cwd {:workspace? false} {:workspace (str dir "/ws")} dir)))
        (is (= [] (dash/projects cwd {:workspace? true} {} dir)) "~/Code/github.com under home, here none")
        (is (= :invalid-input (:kind (error-data #(dash/projects cwd {:projects ["nope"]} {} dir)))))))))

(deftest a-directory-counts-as-its-repositorys-main-checkout
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            wt (:path (worktree/create! repo {:branch "b"}))]
        (.mkdirs (io/file repo "src"))
        (is (= repo (dash/project-root repo)))
        (is (= repo (dash/project-root (str repo "/src"))))
        (is (= repo (dash/project-root wt)) "a worktree")
        (is (= repo (dash/project-root (str dir "/repo.worktrees/removed"))) "a worktree that is gone")
        (is (= dir (dash/project-root dir)) "a directory outside any repository")
        (is (= (str dir "/gone") (dash/project-root (str dir "/gone"))))))))

;;;; Snapshot

(deftest pull-requests-carry-checks-and-review-state
  (is (= [{:number 12 :title "fix: a" :url "https://example.invalid/pull/12" :draft? true :branch "issue-7"
           :updated-at "2026-10-30T00:00:00Z" :author "me" :review nil :checks :none :check-counts {}}
          {:number 13 :title "feat: b" :url "https://example.invalid/pull/13" :draft? false :branch "b"
           :updated-at "2026-10-30T00:00:00Z" :author nil :review :changes-requested :checks :pending
           :check-counts {:pass 2 :pending 1}}]
         (mapv dash/pr-summary gh-rows))
      "whose a pull request is, :mine?, waits for the user's login")
  (is (= [:fail {:fail 1 :pass 1}]
         ((juxt :checks :check-counts)
          (dash/pr-summary {"statusCheckRollup" [{"__typename" "CheckRun" "status" "COMPLETED" "conclusion" "TIMED_OUT"}
                                                 {"__typename" "StatusContext" "state" "SUCCESS"}]})))))

(deftest snapshot-assembles-each-projects-state
  (with-fixture
    (fn [{:keys [repo wt elsewhere] :as paths}]
      (let [calls (atom {})
            s (sources paths calls)
            _ (dash/snapshot s)
            _ (wait-until #(and (:prs @calls) (:sessions @calls)))
            snap (wait-until #(let [snap (dash/snapshot s)] (when (every? owners-read? (:projects snap)) snap)))
            [there here :as projects] (:projects snap)]
        (testing "projects: the explicit ones and those with runs or turns on the page, by main checkout"
          (is (= [repo elsewhere] (mapv :path projects))
              "the one with something running first, though only the other was given")
          (is (= ["repo" "elsewhere"] (mapv :name projects)))
          (is (= [elsewhere repo] (sort (:prs @calls))) "each project's pull requests are read once")
          (is (= ["example.invalid"] (:viewer @calls)) "the user's login is read once for every project on a host")
          (is (= [[elsewhere repo]] (:sessions @calls)) "sessions are read once for every project"))
        (testing "activity and what needs a look, by project and across them"
          (is (= [:active :recent] (mapv :activity projects)))
          (is (= [{:running-turns 1 :waiting-gates 1} {:interrupted-runs 1}] (mapv :counts projects)))
          (is (= {:running-turns 1 :waiting-gates 1 :interrupted-runs 1} (:summary snap))))
        (testing "durable runs: current steps, wave, gates, spend and budget; old finished ones are left out"
          (is (= [{:id "crashed" :status :interrupted :current [[[:issue 9]]]}]
                 (mapv #(select-keys % [:id :status :current]) (:runs here)))
              "a run whose owner died shows the step it stopped in")
          (is (not-any? #(contains? % :older-runs) projects))
          (let [[running waiting] (:runs there)]
            (is (= ["running" "waiting"] (mapv :id (:runs there))) "newest first")
            (is (= {:recipe "work-issues" :status :running :current [[[:issue 8]]] :wave {:wave 1 :waves 3}
                    :spent-usd 0.75 :budget-usd 2.0 :cwd repo}
                   (select-keys running [:recipe :status :current :wave :spent-usd :budget-usd :cwd])))
            (is (= {:status :waiting :current [] :gates [{:gate [:merge] :message "Merge?" :choices ["merge" "close"]}]}
                   (select-keys waiting [:status :current :gates])))
            (is (not-any? #(contains? waiting %) [:spent-usd :budget-usd :wave]))))
        (testing "turns: running, and abandoned and finished within the window, with elapsed time and owner liveness"
          (is (= [] (:turns here)))
          (is (= [["t-run" :running] ["t-gone" :abandoned] ["t-done" :finished]]
                 (mapv (juxt :turn-id :state) (:turns there)))
              "t-stale, abandoned with its last receipt older than the window, is left out")
          (let [[run gone done] (:turns there)]
            (is (= {:recipe "work-issue" :provider :claude :model "m" :cj/receipt :status :last-event :tool-use
                    :events 9 :cwd wt :pid (:pid (liveness/current))}
                   (select-keys run [:recipe :provider :model :cj/receipt :last-event :events :cwd :pid])))
            (is (<= 89000 (- (System/currentTimeMillis) (.toEpochMilli (Instant/parse (:started-at run)))) 150000)
                "a running turn carries when it started")
            (is (not (contains? run :elapsed-ms)) "the page counts a running turn's time, so it is not in the snapshot")
            (is (= 100000 (:elapsed-ms done)) "a finished turn's duration")
            (is (<= 99000 (:elapsed-ms gone) 101000) "an abandoned turn's time to its last receipt")))
        (testing "worktrees with claims and whether the claimant is alive"
          (is (nil? (:worktrees here)))
          (is (str/includes? (get-in here [:errors :worktrees]) "not a git repository"))
          (is (= [[repo true false] [wt false true]] (mapv (juxt :path :main? :claimed?) (:worktrees there))))
          (is (= {:what "work-issues 7" :live? true :pid (:pid (liveness/current))}
                 (select-keys (:owner (second (:worktrees there))) [:what :live? :pid]))))
        (testing "pull requests and sessions"
          (is (= [[12 "me" true] [13 nil false]] (mapv (juxt :number :author :mine?) (:prs there))))
          (is (= "https://example.invalid/pulls" (:prs-url there)))
          (is (not-any? #(contains? there %) [:other-prs :more-prs?]) "every open pull request is listed")
          (is (= [{:provider :claude :id "s1" :title "Fix it" :last-event-at "2026-10-30T00:00:00Z"}] (:sessions there))))
        (testing "a snapshot is plain EDN"
          (is (= snap (edn/read-string (pr-str snap)))))))))

(deftest a-failed-turn-keeps-its-status-and-error
  (with-directory
    (fn [dir]
      (let [root (str dir "/receipts")]
        (receipts! root "work-issue-failed"
                   (receipt "t-failed" :start dead-owner (ago 60000) {:cwd dir :provider :claude})
                   (receipt "t-failed" :finish dead-owner (ago 30000)
                            {:status :failed :session nil :error {:kind :provider-failed} :duration-ms 2000}))
        (is (= [{:turn-id "t-failed" :state :finished :status :failed :error {:kind :provider-failed} :elapsed-ms 2000}]
               (mapv #(select-keys % [:turn-id :state :status :error :elapsed-ms])
                     (dash/live-turns root (System/currentTimeMillis))))
            "the page's outcome column reads :status and :error from the finished turn")))))

(deftest a-failing-remote-read-is-reported-and-kept
  (with-fixture
    (fn [{:keys [repo] :as paths}]
      (let [s (assoc (sources paths (atom {})) :projects [repo]
                     :open-prs (fn [_] (throw (ex-info "gh: not logged in" {})))
                     :recent-sessions (fn [_ _] (throw (ex-info "Recent sessions need pod-sqlite; see cj doctor" {}))))
            _ (dash/snapshot s)
            snap (wait-until #(let [snap (dash/snapshot s)] (when (and (:errors snap) (get-in snap [:projects 0 :errors :prs])) snap)))]
        (is (= {:sessions "Recent sessions need pod-sqlite; see cj doctor"} (:errors snap)))
        (is (= "gh: not logged in" (get-in snap [:projects 0 :errors :prs])))
        (is (nil? (get-in snap [:projects 0 :prs])))))))

(deftest sessions-are-read-one-read-at-a-time-as-projects-come-and-go
  (with-directory
    (fn [dir]
      (let [[a b] (for [n ["a" "b"]] (doto (str dir "/" n) (-> io/file .mkdirs)))
            reads (atom [])
            release (promise)
            s {:runs-root (str dir "/runs") :receipts-root (str dir "/receipts") :cache (atom {})
               :open-prs (fn [_] [])
               :recent-sessions (fn [projects _]
                                  (swap! reads conj projects)
                                  @release
                                  (zipmap projects (repeat [{:provider :claude :id "s1"}])))}
            snapshot #(dash/snapshot (assoc s :projects %))
            sessions #(mapv (comp count :sessions) (:projects (snapshot %)))]
        (snapshot [a])
        (is (wait-until #(= [[a]] @reads)) "a read is under way")
        (is (= [a b] (mapv :path (:projects (snapshot [a b])))))
        (snapshot [b])
        (snapshot [a b])
        (is (= [[a]] @reads) "a project that appears or goes starts no read while one is under way")
        (deliver release true)
        (is (wait-until #(= [1 0] (sessions [a b]))) "the read under way finishes for the projects it was given")
        (is (= [[a]] @reads) "and a project that appeared waits for the next read, after remote-ttl-ms")
        (Thread/sleep 5)
        (with-redefs [dash/remote-ttl-ms 0] (snapshot [a b]))
        (is (wait-until #(= [1 1] (sessions [a b]))))
        (is (= [[a] [a b]] @reads))))))

(deftest change-detection-ignores-the-time
  (is (not (dash/changed? {:at "a" :projects []} {:at "b" :projects []})))
  (is (dash/changed? {:at "a" :projects []} {:at "a" :projects [{:path "/r"}]}))
  (let [state (atom {})
        snaps (atom [{:at "1" :projects []} {:at "2" :projects []} {:at "3" :projects [{:path "/r"}]}])
        next! #(with-redefs [dash/snapshot (fn [_] (let [s (first @snaps)] (swap! snaps rest) s))]
                 (dash/refresh! state {}))]
    (next!)
    (is (= [1 "1"] [(:version @state) (get-in @state [:snapshot :at])]))
    (next!)
    (is (= [1 "1"] [(:version @state) (get-in @state [:snapshot :at])]) "unchanged: not sent again")
    (next!)
    (is (= [2 "3"] [(:version @state) (get-in @state [:snapshot :at])]))
    (is (= (get-in @state [:snapshot]) (edn/read-string (:text @state))))
    (with-redefs [dash/snapshot (fn [_] (throw (ex-info "boom" {})))]
      (dash/refresh! state {}))
    (is (= [3 "boom" [{:path "/r"}]] [(:version @state) (get-in @state [:snapshot :error]) (get-in @state [:snapshot :projects])])
        "a failed rebuild keeps the last snapshot, with :error")))

(deftest a-running-turn-alone-is-not-a-change
  (with-fixture
    (fn [{:keys [receipts repo] :as paths}]
      (let [s (sources paths (atom {}))
            state (atom {})
            settled? #(let [projects (get-in @state [:snapshot :projects])]
                        (and (every? owners-read? projects) (every? :sessions projects)))]
        (is (wait-until #(do (dash/refresh! state s) (settled?))) "pull requests and sessions have been read")
        (let [v (:version @state)]
          (is (some #(= :running (:state %)) (mapcat :turns (get-in @state [:snapshot :projects]))))
          (Thread/sleep 100)
          (dash/refresh! state s)
          (dash/refresh! state s)
          (is (= v (:version @state)) "time passing while a turn runs does not change the snapshot")
          (receipts! receipts "work-issue-new"
                     (receipt "t-new" :start (liveness/current) (ago 1000) {:cwd repo :provider :codex}))
          (dash/refresh! state s)
          (dash/refresh! state s)
          (is (= (inc v) (:version @state)) "a new receipt is one change"))))))

(deftest runs-in-flight-come-first-then-the-latest-finished
  (let [run (fn [id status updated] {:id id :status status :updated-at updated})
        finished (for [i (range 8)] (run (str "f" i) :completed (format "2026-10-30T0%d:00:00Z" i)))
        in-flight [(run "r" :running "2026-10-27T00:00:00Z") (run "w" :waiting "2026-10-28T00:00:00Z")
                   (run "i" :interrupted "2026-10-26T00:00:00Z")]
        {:keys [runs older-runs]} (dash/project-runs (concat [(first finished) (first in-flight)] (rest finished)
                                                             (rest in-flight)))]
    (is (= ["r" "w" "i" "f7" "f6" "f5" "f4" "f3"] (mapv :id runs)))
    (is (= 3 older-runs) "the finished runs left out are counted")
    (is (= {:runs [] :older-runs 0} (dash/project-runs [])))))

(deftest projects-with-something-running-come-first
  (let [now (System/currentTimeMillis)
        entry (fn [path & {:as facts}] (merge {:path path :runs [] :turns [] :sessions []} facts))]
    (testing "activity"
      (doseq [[expected e] [[:active (entry "/p" :turns [{:state :running}])]
                            [:active (entry "/p" :runs [{:status :running}])]
                            [:active (entry "/p" :runs [{:status :waiting}])]
                            [:active (entry "/p" :runs [{:status :failed :gates [{:gate [:merge]}]}])]
                            [:recent (entry "/p" :runs [{:status :interrupted}])]
                            [:recent (entry "/p" :runs [{:status :completed}])]
                            [:recent (entry "/p" :turns [{:state :finished}])]
                            [:recent (entry "/p" :sessions [{:last-event-at (ago (* 25 hour))} {:started-at (ago hour)}])]
                            [:recent (entry "/p" :worktrees [{:path "/p" :main? true}
                                                             {:path "/p.worktrees/b" :claimed? true
                                                              :owner {:pid 1 :what "work-issue 7" :live? true}}])]
                            [:quiet (entry "/p" :sessions [{:last-event-at (ago (* 25 hour))} {:id "no time"}])]
                            [:quiet (entry "/p" :worktrees [{:path "/p.worktrees/b" :claimed? false
                                                             :owner {:pid 1 :what "work-issue 7" :live? false}}])]
                            [:quiet (entry "/p" :worktrees [{:path "/p.worktrees/b" :claimed? true
                                                             :owner {:reason "a lock cj did not write"}}])]
                            [:quiet (entry "/p" :worktrees [{:path "/p" :main? true}] :prs [{:number 1 :checks :fail}])]]]
        (is (= expected (dash/activity e now)) (pr-str e))))
    (testing "order: by activity, then the configured order, then the others by path"
      (let [configured ["/w/redismodule-rs" "/w/presa" "/w/clajent" "/w/pod" "/w/presa"]
            entries (shuffle [(entry "/w/redismodule-rs" :activity :quiet) (entry "/w/presa" :activity :quiet)
                              (entry "/w/clajent" :activity :active) (entry "/w/pod" :activity :recent)
                              (entry "/w/zz" :activity :active) (entry "/w/aa" :activity :quiet)
                              (entry "/w/ab" :activity :quiet)])]
        (is (= ["/w/clajent" "/w/zz" "/w/pod" "/w/redismodule-rs" "/w/presa" "/w/aa" "/w/ab"]
               (mapv :path (dash/order-projects entries configured))))))
    (testing "counts of what needs a look, nonzero only"
      (is (= {:running-turns 2 :waiting-gates 3 :interrupted-runs 1 :failing-checks 1}
             (dash/project-counts {:turns [{:state :running} {:state :finished} {:state :running}]
                                   :runs [{:status :waiting :gates [{:gate [:a]} {:gate [:b]}]}
                                          {:status :waiting :gates [{:gate [:c]}]} {:status :interrupted}]}
                                  [{:checks :fail :mine? true} {:checks :pending :mine? true} {:checks :pass :mine? true}])))
      (is (= {} (dash/project-counts {:runs [{:status :completed}] :turns []} nil)))
      (is (= {:failing-checks 2}
             (dash/project-counts {} [{:number 1 :checks :fail :mine? true} {:number 2 :checks :fail :mine? false}
                                      {:number 3 :checks :fail :mine? true} {:number 4 :checks :pass :mine? true}]))
          "failing checks are the user's own pull requests, not another author's")
      (is (= {:failing-checks 2} (dash/project-counts {} [{:checks :fail} {:checks :fail} {:checks :pass}]))
          "every failing one while whose they are is not known"))))

(deftest pull-requests-that-need-a-look-come-first-up-to-the-limit
  (let [prs (vec (for [n (range 1 21)]
                   (cond-> {:number n :updated-at (format "2026-10-%02dT00:00:00Z" n) :mine? false :checks :pass}
                     (= 2 n) (assoc :mine? true)
                     (= 5 n) (assoc :checks :fail)
                     (= 7 n) (assoc :review :changes-requested))))
        numbers (fn [prs options] (update (dash/project-prs prs options) :prs #(mapv :number %)))]
    (is (= {:prs [2 7 5 20 19 18 17 16 15 14] :other-prs 10} (numbers (reverse prs) dash/pull-request-defaults))
        "the user's own, then failing and changes-requested, then the most recently updated, each newest first")
    (is (= {:prs [2 7] :other-prs 18} (numbers (shuffle prs) {:limit 2 :mine-only? false})))
    (is (= {:prs [2] :other-prs 19} (numbers prs {:limit 10 :mine-only? true})) "with :mine-only?, only the user's own")
    (is (= {:prs [] :other-prs 0} (dash/project-prs [] dash/pull-request-defaults))))
  (let [pr (fn [n day & {:as facts}]
             (merge {:number n :updated-at (format "2026-10-%02dT00:00:00Z" day) :mine? false :checks :pass} facts))
        numbers (fn [prs options] (mapv :number (:prs (dash/project-prs prs options))))]
    (is (= [1] (numbers [(pr 3 30 :checks :fail) (pr 1 1 :mine? true)] {:limit 1}))
        "the user's own, however old, before another author's failing one")
    (is (= [2 5 1 3 4] (numbers (shuffle [(pr 1 1 :mine? true) (pr 2 2 :mine? true :review :changes-requested)
                                          (pr 3 30 :checks :fail) (pr 4 31) (pr 5 3 :mine? true)])
                                {:limit 10}))
        "the user's own needing a look, the user's others, others' needing a look, then the rest")
    (doseq [order (take 6 (iterate shuffle [(pr 8 5) (pr 10 5) (pr 9 5) (pr 11 5 :mine? true)]))]
      (is (= [11 10 9 8] (numbers order {:limit 10})) "equal update times go by number, highest first, whatever the order read"))
    (let [unknown (mapv #(dissoc % :mine?) [(pr 1 1) (pr 2 2 :checks :fail) (pr 3 3)])]
      (is (= [2 3 1] (numbers unknown {:limit 10})) "while whose they are is not known: those needing a look, then the newest")
      (is (= [2 3 1] (numbers unknown {:limit 10 :mine-only? true}))
          "and :mine-only? leaves none out, since any of them may be the user's own"))))

(deftest a-project-lists-a-bounded-set-of-pull-requests
  (with-directory
    (fn [dir]
      (let [failing [{"__typename" "CheckRun" "status" "COMPLETED" "conclusion" "FAILURE"}]
            rows (for [[n author checks] [[1 "me" failing] [2 "upstream" failing] [3 "me" failing] [4 "me" []]]]
                   {"number" n "title" (str "pr " n) "url" (str "https://github.com/up/stream/pull/" n)
                    "author" {"login" author} "updatedAt" (format "2026-10-%02dT00:00:00Z" n) "statusCheckRollup" checks})
            s {:runs-root (str dir "/runs") :receipts-root (str dir "/receipts") :projects [dir] :cache (atom {})
               :open-prs (fn [_] (mapv dash/pr-summary rows)) :viewer (fn [_ _] "me") :recent-sessions (fn [_ _] {})
               :pull-requests {:limit 3 :mine-only? false}}
            project #(wait-until (fn [] (let [p (first (:projects (dash/snapshot %)))] (when (owners-read? p) p))))
            p (project s)]
        (is (= [3 1 4] (mapv :number (:prs p))) "the user's failing ones, the user's other one, and not upstream's")
        (is (= 1 (:other-prs p)) "the others are counted")
        (is (= "https://github.com/up/stream/pulls" (:prs-url p)) "with a link to all of them")
        (is (not (contains? p :more-prs?)))
        (is (= {:failing-checks 2} (:counts p)) "the user's own failing pull requests count, not upstream's")
        (let [p (project (assoc s :cache (atom {}) :pull-requests {:limit 1 :mine-only? false}))]
          (is (= [3] (mapv :number (:prs p))))
          (is (= {:failing-checks 2} (:counts p)) "and so do those the list leaves out"))
        (with-redefs [dash/pr-read-limit 4]
          (is (:more-prs? (project (assoc s :cache (atom {}))))
              "when gh listed as many as it was asked for, there may be more"))
        (let [p (project (assoc s :cache (atom {}) :pull-requests {:mine-only? true}))]
          (is (= [[3 1 4] 1] [(mapv :number (:prs p)) (:other-prs p)])
              ":mine-only? without a :limit keeps the default limit and lists only the user's own"))))))

(deftest the-users-login-is-read-apart-from-pull-requests
  (with-directory
    (fn [dir]
      (let [[a b c] (for [n ["a" "b" "c"]] (doto (str dir "/" n) (-> io/file .mkdirs)))
            rows [{"number" 1 "url" "https://github.com/up/stream/pull/1" "author" {"login" "me"} "statusCheckRollup" []}]
            release (promise)
            logins (atom [])
            s {:runs-root (str dir "/runs") :receipts-root (str dir "/receipts") :projects [a b c] :cache (atom {})
               :open-prs (fn [project] (if (= c project) [] (mapv dash/pr-summary rows)))
               :viewer (fn [_ host] (swap! logins conj host) @release "me")
               :recent-sessions (fn [_ _] {})}
            by-path #(into {} (map (juxt :path identity)) (:projects (dash/snapshot s)))]
        (try
          (let [ps (wait-until #(let [ps (by-path)] (when (and (every? :prs (vals ps)) (seq @logins)) ps)))]
            (is (= [[1] [1] []] (mapv #(mapv :number (:prs (ps %))) [a b c]))
                "pull requests show while the login read is blocked")
            (is (not-any? #(contains? % :mine?) (mapcat :prs (vals ps))) "without whose they are")
            (is (= ["github.com"] @logins) "one login read for the projects on a host, none for one without pull requests"))
          (finally (deliver release true)))
        (let [ps (wait-until #(let [ps (by-path)] (when (every? owners-read? (vals ps)) ps)))]
          (is (= [[true] [true] []] (mapv #(mapv :mine? (:prs (ps %))) [a b c]))))
        (Thread/sleep 5)
        (with-redefs [dash/remote-ttl-ms 0]
          (dotimes [_ 3] (by-path) (Thread/sleep 50)))
        (is (= ["github.com"] @logins) "the login is kept for viewer-ttl-ms while pull requests are read again")))))

(deftest a-failed-login-read-is-an-error-and-leaves-owners-unknown
  (with-directory
    (fn [dir]
      (let [failing [{"__typename" "CheckRun" "status" "COMPLETED" "conclusion" "FAILURE"}]
            rows (for [[n author] [[1 "me"] [2 "upstream"]]]
                   {"number" n "url" (str "https://github.com/up/stream/pull/" n) "author" {"login" author}
                    "updatedAt" (format "2026-10-%02dT00:00:00Z" n) "statusCheckRollup" failing})
            api (atom :down)
            s {:runs-root (str dir "/runs") :receipts-root (str dir "/receipts") :projects [dir] :cache (atom {})
               :open-prs (fn [_] (mapv dash/pr-summary rows)) :recent-sessions (fn [_ _] {})
               :pull-requests {:limit 10 :mine-only? true}}
            project #(first (:projects (dash/snapshot s)))]
        (with-redefs [gh/api (fn [_ _] (if (= :down @api) (throw (ex-info "gh: HTTP 502" {})) {"login" "me"}))]
          (let [p (wait-until #(let [p (project)] (when (get-in p [:errors :viewer]) p)))]
            (is (= "gh: HTTP 502" (get-in p [:errors :viewer])) "the page says why it cannot tell whose they are")
            (is (= [2 1] (mapv :number (:prs p))) "with :mine-only?, every pull request still shows")
            (is (not-any? #(contains? % :mine?) (:prs p)) "none is marked as someone else's")
            (is (= {:failing-checks 2} (:counts p)) "and each failing one counts"))
          (reset! api :up)
          (Thread/sleep 5)
          (with-redefs [dash/remote-ttl-ms 0]
            (let [p (wait-until #(let [p (project)] (when (owners-read? p) p)))]
              (is (= [1] (mapv :number (:prs p))) "a failed read is tried again after remote-ttl-ms, not viewer-ttl-ms")
              (is (= [true] (mapv :mine? (:prs p))))
              (is (= {:failing-checks 1} (:counts p)))
              (is (not (contains? (:errors p) :viewer))))))))))

(deftest a-repository-without-a-remote-has-a-note-not-an-error
  (with-fixture
    (fn [{:keys [repo] :as paths}]
      (let [gh-calls (atom 0)
            api-calls (atom [])
            s (-> (sources paths (atom {})) (assoc :projects [repo]) (dissoc :open-prs :viewer))
            project #(some (fn [p] (when (= repo (:path p)) p)) (:projects (dash/snapshot s)))]
        (with-redefs [gh/pr-list (fn [_] (swap! gh-calls inc) [(first gh-rows)])
                      gh/api (fn [endpoint options] (swap! gh-calls inc) (swap! api-calls conj [endpoint (:env options)])
                               {"login" "me"})]
          (let [p (wait-until #(let [p (project)] (when (get-in p [:notes :prs]) p)))]
            (is (= {:prs "no GitHub remote"} (:notes p)))
            (is (not (contains? (:errors p) :prs)))
            (is (zero? @gh-calls) "gh is not run")
            (git/git repo "remote" "add" "origin" "https://github.com/example/repo.git")
            (let [s (assoc s :cache (atom {}))
                  p (wait-until #(let [p (some (fn [p] (when (= repo (:path p)) p)) (:projects (dash/snapshot s)))]
                                   (when (owners-read? p) p)))]
              (is (= [12] (mapv :number (:prs p))) "with a remote, gh lists its pull requests")
              (is (= [["user" {"GH_HOST" "example.invalid"}]] @api-calls)
                  "and gh api user, on the pull requests' host, says whose they are")
              (is (:mine? (first (:prs p))))
              (is (not (contains? p :notes))))))))))

;;;; Recent sessions

(defn- session [cwd at]
  {:provider :claude :id (str cwd "@" at) :title "Resolve this GitHub issue in the current repository." :cwd cwd
   :last-event-at at})

(deftest recent-sessions-read-an-existing-index-only
  (with-directory
    (fn [dir]
      (let [calls (atom [])
            sources {:env {"XDG_STATE_HOME" (str dir "/state")} :home dir :user-config {}}]
        (with-redefs [recall/answer (fn [& _] (swap! calls conj :answer) {})
                      recall/index-command (fn [& _] (swap! calls conj :index) {})]
          (with-redefs [recall/pod-sqlite (constantly nil)]
            (is (= [:pod-unavailable true] ((juxt :kind ::dash/note) (error-data #(dash/recent-sessions ["/p"] sources))))))
          (with-redefs [recall/pod-sqlite (constantly {:binary "/bin/pod-sqlite" :from :path})]
            (is (= [:index-missing true] ((juxt :kind ::dash/note) (error-data #(dash/recent-sessions ["/p"] sources)))))
            (is (not (.exists (io/file dir "state"))) "no index is created"))
          (is (= [] @calls) "without pod-sqlite or an index file the index is neither refreshed nor read"))))))

(deftest recent-sessions-are-the-newest-by-last-activity-after-a-full-refresh
  (with-directory
    (fn [dir]
      (let [env {"XDG_STATE_HOME" (str dir "/state")}
            _ (write! dir "state/cj/recall/index.sqlite" "")
            project "/w/app"
            wt (str project ".worktrees/issue-7-fix")
            spike (str project ".worktrees/spike")
            archive [(session project "2026-10-30T01:00:00Z") (session wt "2026-10-31T03:27:00Z")
                     (session spike "2026-10-30T15:11:00Z") (session wt "2026-10-29T00:00:00Z")
                     (session project "2026-10-31T01:00:00Z") (session (str project "/src") "2026-10-30T20:00:00Z")
                     (session "/w/elsewhere" "2026-10-31T05:00:00Z") (session wt "2026-10-30T23:00:00Z")
                     (session project "2026-10-28T00:00:00Z")]
            calls (atom [])]
        (with-redefs [recall/pod-sqlite (constantly {:binary "/bin/pod-sqlite" :from :path})
                      recall/index-command (fn [ctx _] (swap! calls conj :index) ((:progress ctx) "indexed") {})
                      recall/list-sessions (fn [ctx {:keys [recent]}]
                                             (swap! calls conj :list)
                                             (let [cwd (:cwd ctx)
                                                   under? #(or (= cwd %) (str/starts-with? % (str cwd "/")))]
                                               {:sessions (->> archive (filter (comp under? :cwd))
                                                               (sort-by :last-event-at #(compare %2 %1))
                                                               (take recent) vec)}))]
          (is (= [["2026-10-31T03:27:00Z" 7 "issue-7-fix"] ["2026-10-31T01:00:00Z" nil nil]
                  ["2026-10-30T23:00:00Z" 7 "issue-7-fix"] ["2026-10-30T20:00:00Z" nil nil]
                  ["2026-10-30T15:11:00Z" nil "spike"]]
                 (mapv (juxt :last-event-at :issue :worktree)
                       (get (dash/recent-sessions [project] {:env env :home dir :user-config {}}) project)))
              "the newest five in the project and its worktrees, newest first, with the issue of their worktree")
          (is (= [:index :list :list] @calls) "the index is brought up to date before it is read")
          (testing "a stopped dash stops the refresh between batches and reads nothing"
            (reset! calls [])
            (is (thrown? InterruptedException
                         (dash/recent-sessions [project] {:env env :home dir :user-config {} :running? (atom false)})))
            (is (= [:index] @calls))))))))

(deftest recent-sessions-cover-every-file-recorded-since-the-last-refresh
  (when-let [pod (pod-binary)]
    (with-directory
      (fn [dir]
        (let [env {"CLAUDE_CONFIG_DIR" (str dir "/claude") "CODEX_HOME" (str dir "/codex")
                   "XDG_STATE_HOME" (str dir "/state") "CLAJENT_POD_SQLITE" pod}
              claude! (fn [id cwd at]
                        (write! dir (str "claude/projects/" (recall/claude-project-dir cwd) "/" id ".jsonl")
                                (str (json/write-str {"type" "user" "sessionId" id "cwd" cwd "timestamp" at
                                                      "message" {"content" (str "Session " id)}})
                                     "\n")))]
          (claude! "old" "/w/app" "2026-10-29T00:00:00Z")
          (recall/index-command {:cwd "/w/app" :env env :home "/nonexistent" :pod pod} {})
          (claude! "mid" "/w/app" "2026-10-30T00:00:00Z")
          (claude! "new" "/w/app.worktrees/issue-7-x" "2026-10-31T00:00:00Z")
          (with-redefs [recall/refresh-options {:max-files 1 :max-bytes 67108864}]
            (is (= ["new" "mid" "old"]
                   (mapv :id (get (dash/recent-sessions ["/w/app"] {:env env :home "/nonexistent" :user-config {}})
                                  "/w/app")))
                "more new files than one refresh batch takes are all read")))))))

;;;; Server

(defn- with-dash [paths f]
  (let [d (dash/start! (assoc (sources paths (atom {})) :refresh-ms 100))]
    (try (f d) (finally (dash/stop! d)))))

(defn- get! [d path & {:as options}]
  (http/request (merge {:url (str (:url d) path) :allow-http? true :allow-private? true} options)))

(defn- raw!
  "Send request text to the dash's port and return the response's status line."
  [d request]
  (with-open [socket (Socket. "127.0.0.1" (int (:port d)))]
    (.setSoTimeout socket 5000)
    (doto (.getOutputStream socket) (.write (.getBytes ^String request "UTF-8")) (.flush))
    (.readLine (BufferedReader. (InputStreamReader. (.getInputStream socket) "UTF-8")))))

(defn- raw-all!
  "Send request text to the dash's port and return everything it sends until
  it closes the connection; throws when that takes more than 3 s."
  [d request]
  (with-open [socket (Socket. "127.0.0.1" (int (:port d)))]
    (.setSoTimeout socket 3000)
    (doto (.getOutputStream socket) (.write (.getBytes ^String request "UTF-8")) (.flush))
    (slurp (.getInputStream socket) :encoding "UTF-8")))

(defn- next-snapshot
  "The next snapshot event's data read from an event stream, as EDN."
  [^BufferedReader reader]
  (loop [event nil]
    (let [line (.readLine reader)]
      (cond (nil? line) nil
            (= "event: snapshot" line) (recur :snapshot)
            (and (= :snapshot event) (str/starts-with? line "data: ")) (edn/read-string (subs line 6))
            :else (recur (when-not (str/blank? line) event))))))

(deftest the-server-binds-loopback-and-answers-local-gets-only
  (with-fixture
    (fn [paths]
      (with-dash paths
        (fn [d]
          (is (= "127.0.0.1" (:host d)))
          (is (= (str "http://127.0.0.1:" (:port d)) (:url d)))
          (let [page (get! d "/")
                csp (get-in page [:headers "content-security-policy"])
                directives (into {} (for [d (str/split csp #";\s*") :let [[k & vs] (str/split (str/trim d) #"\s+")]]
                                      [k (set vs)]))
                scripts (re-seq #"<script src=\"([^\"]+)\"([^>]*)>" (:body page))]
            (is (= 200 (:status page)))
            (is (str/starts-with? (get-in page [:headers "content-type"]) "text/html"))
            (is (str/includes? (:body page) "application/x-scittle"))
            (is (str/includes? (:body page) "scittle.reagent.js"))
            (is (str/includes? (:body page) "/events"))
            (testing "the page's scripts are pinned, with integrity hashes, and the only ones its CSP allows"
              (is (= 4 (count scripts)))
              (is (= (set (keys dash/cdn-scripts)) (set (map second scripts))))
              (doseq [[_ src attributes] scripts]
                (is (re-find #"@\d+\.\d+\.\d+/" src) src)
                (is (str/includes? attributes (str "integrity=\"" (dash/cdn-scripts src) "\"")) src)
                (is (re-find #"^sha384-[A-Za-z0-9+/]{64}$" (dash/cdn-scripts src)) src)
                (is (str/includes? attributes "crossorigin=\"anonymous\"") src))
              (is (= #{"'none'"} (directives "default-src")))
              (is (= (set (keys dash/cdn-scripts)) (directives "script-src")))
              (is (= #{"'self'"} (directives "connect-src")))
              (is (= #{"'none'"} (directives "frame-ancestors")))
              (is (= #{"'unsafe-inline'"} (directives "style-src")))))
          (let [r (get! d "/snapshot.edn")]
            (is (= 200 (:status r)))
            (is (str/starts-with? (get-in r [:headers "content-type"]) "application/edn"))
            (is (vector? (:projects (edn/read-string (:body r))))))
          (is (= 404 (:status (get! d "/nope"))))
          (testing "HEAD gets GET's status and headers without a body, and starts no event stream"
            (doseq [[path status type] [["/" 200 "text/html"] ["/snapshot.edn" 200 "application/edn"]
                                        ["/events" 200 "text/event-stream"] ["/nope" 404 "text/plain"]]]
              (let [r (get! d path :method :head :timeout-ms 5000)]
                (is (= [status ""] [(:status r) (:body r)]) path)
                (is (str/starts-with? (get-in r [:headers "content-type"]) type) path)))
            (let [response (raw-all! d (str "HEAD /events HTTP/1.1\r\nHost: 127.0.0.1:" (:port d)
                                            "\r\nConnection: close\r\n\r\n"))]
              (is (str/starts-with? response "HTTP/1.1 200") "the connection closes: no stream holds it open")
              (is (not (str/includes? response "event:")))))
          (doseq [path ["/" "/snapshot.edn" "/events" "/nope"]
                  method [:post :put :delete :patch :options]]
            (let [r (get! d path :method method :body "x")]
              (is (= [405 "GET, HEAD"] [(:status r) (get-in r [:headers "allow"])]) (str method " " path))))
          (testing "a request naming another host is refused, as DNS rebinding would send it"
            (is (= "HTTP/1.1 403 Forbidden"
                   (raw! d (str "GET /snapshot.edn HTTP/1.1\r\nHost: evil.example:" (:port d) "\r\nConnection: close\r\n\r\n"))))
            (is (str/starts-with? (raw! d (str "GET /snapshot.edn HTTP/1.1\r\nHost: localhost:" (:port d)
                                               "\r\nConnection: close\r\n\r\n"))
                                  "HTTP/1.1 200"))))))))

(deftest snapshots-are-delivered-as-server-sent-events
  (with-fixture
    (fn [{:keys [receipts repo] :as paths}]
      (with-dash paths
        (fn [d]
          (with-open [socket (Socket. "127.0.0.1" (int (:port d)))]
            (.setSoTimeout socket 10000)
            (doto (.getOutputStream socket)
              (.write (.getBytes (str "GET /events HTTP/1.1\r\nHost: 127.0.0.1:" (:port d) "\r\n\r\n") "UTF-8"))
              (.flush))
            (let [reader (BufferedReader. (InputStreamReader. (.getInputStream socket) "UTF-8"))
                  first-snap (next-snapshot reader)]
              (is (= (mapv :path (:projects first-snap)) (mapv :path (:projects (edn/read-string (:body (get! d "/snapshot.edn")))))))
              (is (not-any? #(= "t-new" (:turn-id %)) (mapcat :turns (:projects first-snap))))
              (receipts! receipts "work-issue-new"
                         (receipt "t-new" :start (liveness/current) (ago 1000) {:cwd repo :provider :codex}))
              (testing "a change is sent as the next snapshot"
                (is (some #(= "t-new" (:turn-id %))
                          (mapcat :turns (:projects (loop [n 0]
                                                      (let [snap (next-snapshot reader)]
                                                        (if (or (some #(= "t-new" (:turn-id %)) (mapcat :turns (:projects snap)))
                                                                (< 50 n))
                                                          snap
                                                          (recur (inc n)))))))))))))))))

(deftest stopping-the-dash-stops-a-blocked-read
  (with-fixture
    (fn [paths]
      (let [reader (promise)
            interrupted (promise)
            s (assoc (sources paths (atom {}))
                     :refresh-ms 100
                     :open-prs (fn [_]
                                 (deliver reader (Thread/currentThread))
                                 (try @(promise)
                                      (catch InterruptedException e (deliver interrupted true) (throw e)))))
            d (dash/start! s)]
        (try
          (is (instance? Thread (deref reader 5000 nil)) "a pull request read is under way")
          (finally (dash/stop! d)))
        (is (true? (deref interrupted 0 false)) "stop! interrupted it")
        (is (not (.isAlive ^Thread @reader)) "and it had ended when stop! returned")
        (is (not-any? #(or (:value %) (:error %))
                      (for [[k v] @(:cache s) :when (and (vector? k) (= ::dash/prs (first k)))] v))
            "a read stopped by stop! records nothing")))))

(deftest a-stopped-dash-starts-no-reads
  (with-directory
    (fn [dir]
      (let [calls (atom 0)
            workers (atom #{})
            snap (dash/snapshot {:runs-root (str dir "/runs") :receipts-root (str dir "/receipts") :projects [dir]
                                 :cache (atom {}) :workers workers :running? (atom false)
                                 :open-prs (fn [_] (swap! calls inc) [])
                                 :recent-sessions (fn [_ _] (swap! calls inc) {})})]
        (is (= [dir] (mapv :path (:projects snap))))
        (Thread/sleep 100)
        (is (zero? @calls) "neither pull requests nor sessions are read")
        (is (= #{} @workers))))))

(deftest a-refresh-that-outlasts-stop-starts-no-reads
  (with-directory
    (fn [dir]
      (let [prs (atom 0)
            ticks (atom 0)
            blocked (promise)
            release (promise)]
        (with-redefs [dash/remote-ttl-ms 0
                      dash/stop-wait-ms 100
                      dash/live-turns (fn [_ _]
                                        (when (= 2 (swap! ticks inc))
                                          (deliver blocked (Thread/currentThread))
                                          (loop [] (when-not (try @release (catch InterruptedException _ nil)) (recur))))
                                        [])]
          (let [d (dash/start! {:runs-root (str dir "/runs") :receipts-root (str dir "/receipts") :projects [dir]
                                :refresh-ms 50
                                :open-prs (fn [_] (swap! prs inc) [])
                                :recent-sessions (fn [_ _] {})})
                collector (deref blocked 5000 nil)]
            (is (instance? Thread collector) "the refresh thread's first rebuild is under way, and ignores interrupts")
            (dash/stop! d)
            (is (.isAlive ^Thread collector) "it outlasted stop!")
            (let [n @prs]
              (is (= 1 n) "start!'s first snapshot read pull requests once")
              (deliver release true)
              (.join ^Thread collector 5000)
              (is (not (.isAlive ^Thread collector)) "the rebuild went on and ended")
              (Thread/sleep 200)
              (is (= n @prs) "without starting another read, though one was due"))))))))

(defn- stamps
  "Every file under dir with its size and last-modified time."
  [dir]
  (into (sorted-map) (for [^java.io.File f (file-seq (io/file dir)) :when (.isFile f)]
                       [(.getPath f) [(.length f) (.lastModified f)]])))

(deftest no-endpoint-writes
  (with-fixture
    (fn [{:keys [repo] :as paths}]
      (let [dir (.getParent (io/file repo))
            before (stamps dir)]
        (with-dash paths
          (fn [d]
            (doseq [path ["/" "/snapshot.edn" "/nope"]]
              (get! d path))
            (doseq [path ["/" "/snapshot.edn" "/events" "/nope"]]
              (get! d path :method :head :timeout-ms 5000)
              (doseq [method [:post :put :patch :delete]]
                (get! d path :method method :body "{}")))
            (with-open [socket (Socket. "127.0.0.1" (int (:port d)))]
              (.setSoTimeout socket 10000)
              (doto (.getOutputStream socket)
                (.write (.getBytes (str "GET /events HTTP/1.1\r\nHost: 127.0.0.1:" (:port d) "\r\n\r\n") "UTF-8"))
                (.flush))
              (is (map? (next-snapshot (BufferedReader. (InputStreamReader. (.getInputStream socket) "UTF-8"))))))
            (Thread/sleep 300)))
        (is (= before (stamps dir)) "runs, receipts, the repository and its worktrees are unchanged")))))

;;;; Page

(defn- page-defs
  "The values of the page's top-level defs named in names, read from its
  scittle script and evaluated in a new namespace with clojure.string as
  string. stubs is a map of symbol to form, defined first, for the defs the
  wanted ones use that need a browser."
  [names stubs]
  (let [html (slurp (io/resource "clajent/cli/dash.html") :encoding "UTF-8")
        script (second (re-find #"(?s)<script type=\"application/x-scittle\">(.*?)</script>" html))
        reader (java.io.PushbackReader. (java.io.StringReader. script))
        forms (take-while #(not= ::eof %) (repeatedly #(read {:eof ::eof} reader)))
        page (create-ns (gensym "clajent.dash-page"))]
    (binding [*ns* page]
      (eval '(clojure.core/refer-clojure))
      (eval '(clojure.core/alias 'string 'clojure.string))
      (doseq [[sym form] stubs] (eval (list 'def sym form)))
      (doseq [form forms :when (and (seq? form) (#{'def 'defn} (first form)) (names (second form)))]
        (eval form)))
    (into {} (for [sym names]
               [sym @(or (ns-resolve page sym) (throw (ex-info (str "The page has no def " sym ".") {:def sym})))]))))

(deftest the-turns-table-shows-a-finished-turns-outcome-apart-from-its-state
  (let [{:syms [turn-cols]} (page-defs '#{label tones tone base outcome turn-cols} '{elapsed (fn [_] nil)})
        cells (fn [turn] (into {} (for [[title f] turn-cols] [title (f turn)])))]
    (is (= ["recipe" "provider" "state" "outcome" "elapsed" "latest" "where" "run"] (mapv first turn-cols)))
    (testing "finished says a finish receipt arrived, not that the turn succeeded, so it has no tone"
      (doseq [status [:completed :failed]]
        (is (= [:span {:class ""} "finished"] ((cells {:state :finished :status status}) "state")) status)))
    (testing "a finished turn that failed shows its status as bad, with its error kind"
      (is (= [:span [:span {:class "bad"} "failed"] [:span.muted " provider-failed"]]
             ((cells {:state :finished :status :failed :error {:kind :provider-failed}}) "outcome"))))
    (testing "a finished turn that completed shows its status as ok"
      (is (= [:span [:span {:class "ok"} "completed"] nil]
             ((cells {:state :finished :status :completed :session {:provider :claude :id "s1"}}) "outcome"))))
    (testing "a cancelled or timed-out turn is bad"
      (doseq [status [:cancelled :timed-out]]
        (is (= [:span [:span {:class "bad"} (name status)] nil]
               ((cells {:state :finished :status status}) "outcome"))
            status)))
    (testing "a running or abandoned turn keeps its state and has no outcome"
      (is (= {"state" [:span {:class "ok"} "running"] "outcome" nil}
             (select-keys (cells {:state :running}) ["state" "outcome"])))
      (is (= {"state" [:span {:class "bad"} "abandoned"] "outcome" nil}
             (select-keys (cells {:state :abandoned}) ["state" "outcome"]))))))

(defn- hiccup-text
  "The text of hiccup h: its strings, in order, without tags or attributes."
  [h]
  (cond (string? h) h
        (vector? h) (apply str (map hiccup-text (rest h)))
        (seq? h) (apply str (map hiccup-text h))
        :else ""))

(defn- hrefs [h]
  (vec (keep #(when (map? %) (:href %)) (tree-seq #(or (vector? %) (seq? %)) seq h))))

(defn- clicks
  "The :on-click handlers in hiccup h, in order."
  [h]
  (vec (keep #(when (map? %) (:on-click %)) (tree-seq #(or (vector? %) (seq? %)) seq h))))

(deftest a-quiet-project-is-one-line-until-opened
  (let [{:syms [project-view quiet-line expanded]}
        (page-defs '#{counted count-kinds quiet-line anchor toggle! project-view expanded}
                   '{expanded (atom #{}) project-body (fn [p] [:div "body of " (:name p)])})
        quiet {:name "presa" :path "/w/presa" :activity :quiet :worktrees [{:path "/w/presa"} {:path "/w/x"}]
               :prs [{:number 1}] :other-prs 42 :counts {:failing-checks 1}}
        body (fn [view] (when-let [[f p] (nth view 3)] (hiccup-text (f p))))
        render (fn [p] (project-view 3 p (contains? @expanded (:path p))))]
    (is (= "2 worktrees, 43 open pull requests, 1 pull request failing checks" (quiet-line quiet)))
    (is (= "1 worktree, 50+ open pull requests"
           (quiet-line {:worktrees [{}] :prs [] :other-prs 50 :more-prs? true})))
    (is (= "1 worktree, could not read prs" (quiet-line {:worktrees [{}] :errors {:prs "gh: not logged in"}}))
        "before or without a pull request read, the line has no count of them")
    (let [view (render quiet)]
      (is (= [:section.project {:id "project-3"}] (subvec view 0 2)))
      (is (= "▸ presa /w/presa 2 worktrees, 43 open pull requests, 1 pull request failing checks"
             (hiccup-text (nth view 2))))
      (is (nil? (body view)) "closed: one line")
      ((first (clicks view)))
      (is (= #{"/w/presa"} @expanded) "a click opens it, by path"))
    (testing "an opened project stays open as it turns active and quiet again, in the same element"
      (doseq [activity [:quiet :active :recent :quiet]]
        (let [view (render (assoc quiet :activity activity))]
          (is (= [:section.project {:id "project-3"}] (subvec view 0 2)) activity)
          (is (= "body of presa" (body view)) activity))))
    (let [view (render quiet)]
      (is (= "▾ presa /w/presa" (hiccup-text (nth view 2))) "open: the heading without the line")
      ((first (clicks view)))
      (is (= #{} @expanded) "a second click closes it")
      (is (nil? (body (render quiet)))))
    (doseq [activity [:active :recent]]
      (let [view (render (assoc quiet :activity activity))]
        (is (= [:section.project {:id "project-3"} [:h2 "presa" " " [:span.path "/w/presa"]]] (subvec view 0 3))
            activity)
        (is (= "body of presa" (body view)) "a project that is not quiet is always open")))))

(deftest the-summary-strip-links-each-count-to-its-projects
  (let [{:syms [summary-strip expanded]} (page-defs '#{counted count-kinds anchor open! summary-strip expanded}
                                                    '{expanded (atom #{})})
        projects [{:name "clajent" :path "/w/clajent" :counts {:running-turns 2 :waiting-gates 1}}
                  {:name "presa" :path "/w/presa" :counts {}}
                  {:name "redismodule-rs" :path "/w/redismodule-rs" :counts {:running-turns 1 :failing-checks 1}}]
        strip (summary-strip projects {:running-turns 3 :waiting-gates 1 :failing-checks 1})]
    (is (= :nav.summary (first strip)))
    (is (= ["3 running turns: clajent 2, redismodule-rs 1" "1 waiting gate: clajent"
            "1 pull request failing checks: redismodule-rs"]
           (mapv hiccup-text (second strip)))
        "in a fixed order, with each project's share when more than one has some")
    (is (= ["#project-0" "#project-2" "#project-0" "#project-2"] (hrefs strip)))
    ((last (clicks strip)))
    (is (= #{"/w/redismodule-rs"} @expanded) "a link opens its project")
    (is (nil? (summary-strip projects {})) "nothing needs a look: no strip")))

(deftest a-bounded-pull-request-list-says-how-many-it-leaves-out
  (let [{:syms [pr-part]} (page-defs '#{label tones tone table pr-cols pr-part} {})]
    (is (= "Pull requests40+ more not shown; all open pull requests"
           (hiccup-text (pr-part {:prs [] :other-prs 40 :more-prs? true :prs-url "https://github.com/up/stream/pulls"}))))
    (is (= ["https://github.com/up/stream/pulls"]
           (hrefs (pr-part {:prs [] :other-prs 40 :prs-url "https://github.com/up/stream/pulls"}))))
    (is (nil? (pr-part {:prs []})) "no open pull requests: no section")
    (is (= "Pull requestsloading" (hiccup-text (pr-part {:prs nil}))))
    (is (nil? (pr-part {:prs nil :notes {:prs "no GitHub remote"}})))))
