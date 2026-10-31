(ns clajent.cli-dash-test
  (:require [clajent.cli-support :refer [issues-repo!]]
            [clajent.cli.dash :as dash]
            [clajent.http :as http]
            [clajent.internal.liveness :as liveness]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clajent.worktree :as worktree]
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
    "headRefName" "issue-7" "reviewDecision" "" "updatedAt" "2026-10-30T00:00:00Z" "statusCheckRollup" []}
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
   :recent-sessions (fn [projects _]
                      (swap! calls update :sessions (fnil conj []) projects)
                      (zipmap projects (repeat [{:provider :claude :id "s1" :title "Fix it"
                                                 :last-event-at "2026-10-30T00:00:00Z"}])))})

(defn- wait-until [f]
  (loop [n 0]
    (or (f) (when (< n 200) (Thread/sleep 25) (recur (inc n))))))

;;;; Arguments and settings

(deftest parse-args
  (is (= {:port 0 :projects [] :workspace? false} (dash/parse-args [])))
  (is (= {:port 7777 :projects ["a" "/b"] :workspace? true}
         (dash/parse-args ["--port" "7777" "--project" "a" "--workspace" "--project" "/b"])))
  (doseq [bad [["--port"] ["--port" "x"] ["--port" "70000"] ["--project"] ["--host" "0.0.0.0"] ["serve"]]]
    (is (= :invalid-input (:kind (error-data #(dash/parse-args bad)))) (pr-str bad))))

(deftest settings-come-from-the-users-cj-edn
  (is (= {:projects [] :workspace nil} (dash/settings {} "/home/u")))
  (is (= {:projects ["/home/u/src/a" "/b"] :workspace "/home/u/Code/github.com"}
         (dash/settings {:dash {:projects ["~/src/a" "/b"] :workspace true}} "/home/u")))
  (is (= "/w" (:workspace (dash/settings {:dash {:workspace "/w"}} "/home/u"))))
  (doseq [bad [[] {:projects "a"} {:projects ["relative"]} {:workspace "relative"} {:workspace 1} {:other 1}]]
    (is (= :invalid-config (:kind (error-data #(dash/settings {:dash bad} "/home/u")))) (pr-str bad))))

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
           :updated-at "2026-10-30T00:00:00Z" :review nil :checks :none :check-counts {}}
          {:number 13 :title "feat: b" :url "https://example.invalid/pull/13" :draft? false :branch "b"
           :updated-at "2026-10-30T00:00:00Z" :review :changes-requested :checks :pending
           :check-counts {:pass 2 :pending 1}}]
         (mapv dash/pr-summary gh-rows)))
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
            snap (wait-until #(let [snap (dash/snapshot s)] (when (every? :prs (:projects snap)) snap)))
            [here there :as projects] (:projects snap)]
        (testing "projects: the explicit ones and those with runs or turns on the page, by main checkout"
          (is (= [elsewhere repo] (mapv :path projects)))
          (is (= ["elsewhere" "repo"] (mapv :name projects)))
          (is (= [elsewhere repo] (sort (:prs @calls))) "each project's pull requests are read once")
          (is (= [[elsewhere repo]] (:sessions @calls)) "sessions are read once for every project"))
        (testing "durable runs: current steps, wave, gates, spend and budget; old finished ones are left out"
          (is (= [] (:runs here)))
          (let [[running waiting] (:runs there)]
            (is (= ["running" "waiting"] (mapv :id (:runs there))) "newest first")
            (is (= {:recipe "work-issues" :status :running :current [[[:issue 8]]] :wave {:wave 1 :waves 3}
                    :spent-usd 0.75 :budget-usd 2.0 :cwd repo}
                   (select-keys running [:recipe :status :current :wave :spent-usd :budget-usd :cwd])))
            (is (= {:status :waiting :current [] :gates [{:gate [:merge] :message "Merge?" :choices ["merge" "close"]}]}
                   (select-keys waiting [:status :current :gates])))
            (is (not-any? #(contains? waiting %) [:spent-usd :budget-usd :wave]))))
        (testing "turns: running, abandoned and recently finished, with elapsed time and owner liveness"
          (is (= [] (:turns here)))
          (is (= [["t-run" :running] ["t-gone" :abandoned] ["t-done" :finished]]
                 (mapv (juxt :turn-id :state) (:turns there))))
          (let [[run gone done] (:turns there)]
            (is (= {:recipe "work-issue" :provider :claude :model "m" :cj/receipt :status :last-event :tool-use
                    :events 9 :cwd wt :pid (:pid (liveness/current))}
                   (select-keys run [:recipe :provider :model :cj/receipt :last-event :events :cwd :pid])))
            (is (<= 90000 (:elapsed-ms run) (+ 90000 60000)) "a running turn's time so far")
            (is (= 100000 (:elapsed-ms done)) "a finished turn's duration")
            (is (<= 99000 (:elapsed-ms gone) 101000) "an abandoned turn's time to its last receipt")))
        (testing "worktrees with claims and whether the claimant is alive"
          (is (nil? (:worktrees here)))
          (is (str/includes? (get-in here [:errors :worktrees]) "not a git repository"))
          (is (= [[repo true false] [wt false true]] (mapv (juxt :path :main? :claimed?) (:worktrees there))))
          (is (= {:what "work-issues 7" :live? true :pid (:pid (liveness/current))}
                 (select-keys (:owner (second (:worktrees there))) [:what :live? :pid]))))
        (testing "pull requests and sessions"
          (is (= [12 13] (mapv :number (:prs there))))
          (is (= [{:provider :claude :id "s1" :title "Fix it" :last-event-at "2026-10-30T00:00:00Z"}] (:sessions there))))
        (testing "a snapshot is plain EDN"
          (is (= snap (edn/read-string (pr-str snap)))))))))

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
          (let [page (get! d "/")]
            (is (= 200 (:status page)))
            (is (str/starts-with? (get-in page [:headers "content-type"]) "text/html"))
            (is (str/includes? (:body page) "application/x-scittle"))
            (is (str/includes? (:body page) "scittle.reagent.js"))
            (is (str/includes? (:body page) "/events")))
          (let [r (get! d "/snapshot.edn")]
            (is (= 200 (:status r)))
            (is (str/starts-with? (get-in r [:headers "content-type"]) "application/edn"))
            (is (vector? (:projects (edn/read-string (:body r))))))
          (is (= 404 (:status (get! d "/nope"))))
          (doseq [method [:post :put :delete :patch]]
            (let [r (get! d "/snapshot.edn" :method method :body "x")]
              (is (= [405 "GET"] [(:status r) (get-in r [:headers "allow"])]) (pr-str method))))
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
            (doseq [method [:post :put :delete]]
              (get! d "/snapshot.edn" :method method :body "{}")
              (get! d "/events" :method method :body "{}"))
            (with-open [socket (Socket. "127.0.0.1" (int (:port d)))]
              (.setSoTimeout socket 10000)
              (doto (.getOutputStream socket)
                (.write (.getBytes (str "GET /events HTTP/1.1\r\nHost: 127.0.0.1:" (:port d) "\r\n\r\n") "UTF-8"))
                (.flush))
              (is (map? (next-snapshot (BufferedReader. (InputStreamReader. (.getInputStream socket) "UTF-8"))))))
            (Thread/sleep 300)))
        (is (= before (stamps dir)) "runs, receipts, the repository and its worktrees are unchanged")))))
