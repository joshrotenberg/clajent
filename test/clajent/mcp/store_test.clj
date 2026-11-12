(ns clajent.mcp.store-test
  "Engines sharing a store, and the store contract. The SQLite store's tests
  need Babashka with pod-sqlite on the PATH and are skipped elsewhere."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clajent.mcp.engine :as e]
            [clajent.mcp.store :as store]))

(def fake (.getCanonicalPath (io/file "test/fixtures/fake-claude")))
(def cwd (System/getProperty "user.dir"))

(defn- on-path? [cmd]
  (some #(.canExecute (io/file % cmd)) (str/split (or (System/getenv "PATH") "") #":")))

(def sqlite?
  (and (System/getProperty "babashka.version") (on-path? "pod-sqlite")))

(defn- temp-db []
  (str (.toFile (java.nio.file.Files/createTempDirectory "store" (make-array java.nio.file.attribute.FileAttribute 0)))
       "/runs.db"))

(def dead-owner
  "An owner whose process is not running."
  {:pid 999999999 :started "1970-01-01T00:00:00Z"})

(defn- eng [s & {:as more}]
  (e/engine (merge {:store s :execution-options {:binary fake}} more)))

(defn- spawn [g prompt & {:as more}]
  (e/spawn g (merge {:provider "claude" :cwd cwd :prompt prompt} more)))

(defn- done [g snap] (first (:runs (e/wait g [(:run snap)] {:timeout-ms 10000}))))

(defn- shared-engines
  "The engine tests, on two engines sharing store s."
  [s]
  (let [a (eng s)
        b (eng s)]
    (testing "ids are unique across the engines"
      (let [x (spawn a "one") y (spawn b "two")]
        (is (not= (:run x) (:run y)))
        (is (not= (:session x) (:session y)))
        (done a x) (done b y)))
    (testing "provider health is shared"
      (done a (spawn a "usage limit 4102444800"))
      (is (= "usage-limit" (:state (first (:providers (e/status b))))))
      (is (thrown-with-msg? Exception #"usage limit" (spawn b "x")))
      (testing "and cleared for both by a later success"
        (#'e/record-health! b {:id "run-x" :started-at (str (java.time.Instant/now))} :claude {:status :completed})
        (is (= "ok" (:state (first (:providers (e/status a))))))))
    (testing "a run is visible to the other engine"
      (let [x (spawn a "hello")
            mine (done a x)
            theirs (done b x)]
        (is (= "succeeded" (:outcome theirs)))
        (is (= (:result mine) (:result theirs)))
        (is (= (:result mine) (:result (e/inspect b (:run x)))))))
    (testing "a session continues in the other engine, and back"
      (let [x (done a (spawn a "first"))
            y (done b (e/follow-up b (:session x) {:prompt "second"}))
            z (done a (e/follow-up a (:session x) {:prompt "third"}))]
        (is (= (:session x) (:session y) (:session z)))
        (is (= (:run x) (get-in y [:resumed :from-run])))
        (is (= (:run y) (get-in z [:resumed :from-run])))
        (is (re-find #"resumed" (get-in z [:result :text])))))
    (testing "a session running in one engine is busy in the other"
      (let [x (done a (spawn a "first"))
            slow (e/follow-up a (:session x) {:prompt "sleep 2"})]
        (is (thrown-with-msg? Exception #"busy in another server"
                              (e/follow-up b (:session x) {:prompt "again"})))
        (testing "and cannot be interrupted there"
          (is (thrown-with-msg? Exception #"running in another server" (e/interrupt b (:run slow)))))
        (done a slow)
        (is (= "succeeded" (:outcome (done b (e/follow-up b (:session x) {:prompt "now"})))))))
    (testing "lanes are shared"
      (let [x (done a (spawn a "context 100" :affinity "shared"))
            y (done b (spawn b "context 200" :affinity "shared"))]
        (is (= "started" (get-in x [:affinity :action])))
        (is (= "followed" (get-in y [:affinity :action])))
        (is (= (:session x) (:session y)))
        (is (= (:affinity y) (get-in (e/inspect a (:run y)) [:affinity])))
        (is (= [{:affinity "shared" :session (:session x) :turns 2 :cwd cwd :context-tokens 200}]
               (filterv #(= "shared" (:affinity %)) (e/lanes a))))))
    (testing "a lane busy in the other engine runs alongside"
      (let [x (done a (spawn a "context 100" :affinity "busy"))
            slow (spawn a "context 100 sleep 2" :affinity "busy")
            y (spawn b "context 100" :affinity "busy")]
        (is (= (:session x) (:session slow)))
        (is (= "parallel" (get-in y [:affinity :action])))
        (done a slow) (done b y)))))

(deftest engines-share-a-memory-store
  (shared-engines (store/memory)))

(deftest engines-share-an-sqlite-store
  (if sqlite?
    (let [s (store/sqlite {:db (temp-db)})]
      (try (shared-engines s) (finally (store/close! s))))
    (println "skipping engines-share-an-sqlite-store: needs Babashka with pod-sqlite on the PATH")))

(deftest a-run-whose-server-exited-is-lost
  (let [s (store/memory)
        gone (eng s :owner dead-owner)
        here (eng s)
        x (done gone (spawn gone "first"))
        slow (e/follow-up gone (:session x) {:prompt "sleep 2" :recipe {:name "explain"}})]
    (testing "while it runs, the other engine sees its recipe"
      (is (= {:name "explain"} (:recipe (e/inspect here (:run slow))))))
    (testing "its run reads as lost"
      (let [snap (done here slow)]
        (is (= {:name "explain"} (:recipe snap)))
        (is (= "finished" (:state snap)))
        (is (= "lost" (:outcome snap)))
        (is (= :lost (get-in snap [:result :error :kind])))))
    (testing "its session is taken over"
      (is (= "succeeded" (:outcome (done here (e/follow-up here (:session x) {:prompt "again"}))))))
    (done gone slow)))

(deftest without-a-store-ids-stay-per-engine
  (let [a (e/engine {:execution-options {:binary fake}})
        b (e/engine {:execution-options {:binary fake}})
        x (done a (spawn a "one"))]
    (is (= (:run x) (:run (done b (spawn b "one")))))
    (is (thrown-with-msg? Exception #"unknown or expired run" (e/inspect b "run-99")))))

;; The store contract

(def long-ago "2000-01-01T00:00:00Z")
(def owner-a {:pid 1 :instance "a"})
(def owner-b {:pid 2 :instance "b"})
(def config {:provider :claude :cwd "/tmp" :model "haiku" :native-options {:allowed-tools ["Read"]}})

(defn- contract [s]
  (testing "ids count per kind"
    (is (= [1 2 1] [(store/next-id! s "run") (store/next-id! s "run") (store/next-id! s "session")])))
  (store/put-session! s {:id "session-1" :config config})
  (testing "a session keeps its config"
    (is (= {:id "session-1" :config config}
           (into {} (remove (comp nil? val)) (dissoc (store/session s "session-1") :created-at))))
    (is (string? (:created-at (store/session s "session-1")))))
  (testing "a deleted session is gone, and deleting an unknown one is harmless"
    (store/put-session! s {:id "session-tmp" :config config})
    (store/delete-session! s "session-tmp")
    (store/delete-session! s "session-tmp")
    (is (nil? (store/session s "session-tmp")))
    (is (some? (store/session s "session-1"))))
  (testing "a claim holds the session until released"
    (is (nil? (store/claim-session! s "session-1" owner-a (constantly false))))
    (is (= owner-a (:owner (store/claim-session! s "session-1" owner-b (constantly false)))))
    (store/release-session! s "session-1" owner-b)
    (is (= owner-a (get-in (store/session s "session-1") [:holder :owner])))
    (store/release-session! s "session-1" owner-a)
    (is (nil? (:holder (store/session s "session-1")))))
  (testing "a stale claim is taken over"
    (is (nil? (store/claim-session! s "session-1" owner-a (constantly false))))
    (is (nil? (store/claim-session! s "session-1" owner-b (fn [h] (= owner-a (:owner h))))))
    (is (= owner-b (get-in (store/session s "session-1") [:holder :owner])))
    (store/release-session! s "session-1" owner-b))
  (testing "a run holds its session until it finishes"
    (is (nil? (store/claim-session! s "session-1" owner-a (constantly false))))
    (store/put-run! s {:id "run-1" :session "session-1" :provider :claude :owner owner-a
                       :started-at "t" :affinity {:key "k" :action "started"} :recipe {:name "review" :target "pr"}})
    (is (= {:owner owner-a :run "run-1"} (:holder (store/session s "session-1"))))
    (is (= {:id "run-1" :session "session-1" :provider :claude :owner owner-a :state "running"
            :started-at "t" :affinity {:key "k" :action "started"} :recipe {:name "review" :target "pr"}}
           (store/run s "run-1")))
    (is (true? (store/finish-run! s "run-1" {:snapshot {:run "run-1" :outcome "succeeded"}
                                              :native-id "n1" :context-tokens 500})))
    (is (false? (store/finish-run! s "run-1" {:snapshot {:run "run-1" :outcome "lost"}})))
    (is (= {:run "run-1" :outcome "succeeded"} (:snapshot (store/run s "run-1"))))
    (is (= "finished" (:state (store/run s "run-1"))))
    (let [row (store/session s "session-1")]
      (is (nil? (:holder row)))
      (is (= ["n1" "run-1" "run-1" 500] ((juxt :native-id :native-run :last-run :context-tokens) row)))))
  (testing "a run without a native id or context keeps the session's native id"
    (store/claim-session! s "session-1" owner-a (constantly false))
    (store/put-run! s {:id "run-2" :session "session-1" :provider :claude :owner owner-a :started-at "t"})
    (store/finish-run! s "run-2" {:snapshot {:run "run-2"}})
    (is (= ["n1" "run-1" "run-2" nil]
           ((juxt :native-id :native-run :last-run :context-tokens) (store/session s "session-1")))))
  (testing "lanes"
    (store/put-lane! s ["k" "explain" "/tmp"] {:session "session-1" :turns 1})
    (store/put-lane! s ["k" nil nil] {:session "session-9" :turns 1})
    (store/bump-lane! s ["k" "explain" "/tmp"] "session-1")
    (store/bump-lane! s ["k" "explain" "/tmp"] "session-other")
    (is (= {:session "session-1" :turns 2} (store/lane s ["k" "explain" "/tmp"])))
    (is (nil? (store/lane s ["nope" nil nil])))
    (is (= {["k" "explain" "/tmp"] {:session "session-1" :turns 2}
            ["k" nil nil] {:session "session-9" :turns 1}}
           (store/lanes s))))
  (testing "provider marks"
    (let [m {:kind :usage-limit :until "2100-01-01T00:00:00Z" :since "2026-01-01T00:00:00Z" :run "run-1"}]
      (store/mark-provider! s :claude m)
      (store/mark-provider! s :codex (assoc m :kind :capacity))
      (is (= {:claude m :codex (assoc m :kind :capacity)} (store/provider-marks s)))
      (store/clear-provider! s :claude "2025-01-01T00:00:00Z")
      (is (= m (:claude (store/provider-marks s))))
      (store/clear-provider! s :claude "2026-01-01T00:00:00Z")
      (is (= #{:codex} (set (keys (store/provider-marks s)))))))
  (testing "forgetting finished runs keeps sessions and running runs"
    (store/claim-session! s "session-1" owner-a (constantly false))
    (store/put-run! s {:id "run-3" :session "session-1" :provider :claude :owner owner-a :started-at "t"})
    (is (= 0 (store/forget-runs! s "2000-01-01T00:00:00Z")))
    (is (= 2 (store/forget-runs! s (str (.plusSeconds (java.time.Instant/now) 5)))))
    (is (nil? (store/run s "run-1")))
    (is (= "running" (:state (store/run s "run-3"))))
    (is (= "n1" (:native-id (store/session s "session-1"))))
    (store/finish-run! s "run-3" {:snapshot {:run "run-3"}}))
  (testing "retention removes orphan rows but preserves referenced sessions"
    (store/put-session! s {:id "orphan" :config config :created-at long-ago})
    (store/put-session! s {:id "held" :config config :created-at long-ago})
    (store/claim-session! s "held" owner-a (constantly false))
    (store/put-session! s {:id "fresh" :config config})
    (store/put-session! s {:id "lane-only" :config config :created-at long-ago})
    (store/put-session! s {:id "run-only" :config config :created-at long-ago})
    (store/put-run! s {:id "live-run" :session "run-only" :owner owner-a :started-at "t"})
    (store/put-lane! s ["keep" nil nil] {:session "lane-only" :turns 1})
    (store/put-lane! s ["missing" nil nil] {:session "missing" :turns 1})
    (store/forget-runs! s "2000-01-01T00:00:00Z")
    (is (nil? (store/session s "orphan")) "old, unheld, no runs or lane: removed")
    (is (some? (store/session s "held")) "held by an engine: kept")
    (is (some? (store/session s "fresh")) "created within the grace period: kept")
    (is (some? (store/session s "lane-only")))
    (is (some? (store/session s "run-only")))
    (is (nil? (store/lane s ["missing" nil nil])))
    (is (nil? (store/lane s ["k" nil nil]))))
  (testing "startup marks unread dead owners lost, for later retention"
    (store/put-session! s {:id "lost-session" :config config :created-at long-ago})
    (store/claim-session! s "lost-session" dead-owner (constantly false))
    (store/put-run! s {:id "lost-run" :session "lost-session" :provider :claude
                       :owner dead-owner :started-at "t" :recipe {:name "review"}
                       :affinity {:key "lost"}})
    (with-redefs-fn {#'e/alive? #(not= dead-owner %)}
      #(eng s))
    (let [r (store/run s "lost-run")]
      (is (= "finished" (:state r)))
      (is (= {:run "lost-run" :session "lost-session" :provider "claude" :started-at "t"
              :state "finished" :outcome "lost" :recipe {:name "review"} :affinity {:key "lost"}
              :result {:error {:kind :lost
                               :message "the process running it (pid 999999999) exited before it finished"}}}
             (:snapshot r))))
    (is (nil? (:holder (store/session s "lost-session"))))
    (testing "an owner whose process exists but whose start instant is unreadable is not lost"
      (let [me {:pid (.pid (java.lang.ProcessHandle/current)) :started "1970-01-01T00:00:00Z"}]
        (store/put-session! s {:id "unread-session" :config config :created-at long-ago})
        (store/put-run! s {:id "unread-run" :session "unread-session" :provider :claude :owner me :started-at "t"})
        (with-redefs-fn {#'e/start-instant (constantly nil)} #(eng s))
        (is (= "running" (:state (store/run s "unread-run"))))
        (testing "while a readable, different start instant means the pid was reused"
          (eng s)
          (is (= "finished" (:state (store/run s "unread-run"))))
          (is (= "lost" (:outcome (:snapshot (store/run s "unread-run"))))))))
    (is (= "running" (:state (store/run s "live-run"))))
    (store/mark-lost! s (constantly false) (constantly {:outcome "lost"}))
    (is (= "review" (get-in (store/run s "lost-run") [:snapshot :recipe :name]))
        "finished snapshots are not overwritten")
    (store/forget-runs! s (str (.plusSeconds (java.time.Instant/now) 5)))
    (is (nil? (store/run s "lost-run")))
    (is (nil? (store/session s "lost-session"))))
  (testing "a lost run does not overwrite a newer run's session metadata"
    (store/put-session! s {:id "taken-over" :config config :created-at long-ago})
    (store/claim-session! s "taken-over" dead-owner (constantly false))
    (store/put-run! s {:id "old-run" :session "taken-over" :owner dead-owner :started-at "t"})
    (store/claim-session! s "taken-over" owner-b (fn [h] (= dead-owner (:owner h))))
    (store/put-run! s {:id "new-run" :session "taken-over" :owner owner-b :started-at "t"})
    (store/finish-run! s "new-run" {:snapshot {:run "new-run"} :native-id "n2" :context-tokens 700})
    (with-redefs-fn {#'e/alive? #(not= dead-owner %)}
      #(eng s))
    (is (= "finished" (:state (store/run s "old-run"))))
    (is (= "lost" (:outcome (:snapshot (store/run s "old-run")))))
    (is (= ["new-run" 700 "n2"]
           ((juxt :last-run :context-tokens :native-id) (store/session s "taken-over")))))
  (testing "a hold by a dead owner with no run is released, then retention removes the session"
    (store/put-session! s {:id "dead-hold" :config config :created-at long-ago})
    (store/claim-session! s "dead-hold" dead-owner (constantly false))
    (store/put-session! s {:id "live-hold" :config config :created-at long-ago})
    (store/claim-session! s "live-hold" owner-a (constantly false))
    (with-redefs-fn {#'e/alive? #(not= dead-owner %)}
      #(eng s))
    (is (nil? (:holder (store/session s "dead-hold"))))
    (is (= owner-a (get-in (store/session s "live-hold") [:holder :owner])) "a live owner's hold stays")
    (store/forget-runs! s "2000-01-01T00:00:00Z")
    (is (nil? (store/session s "dead-hold")))
    (is (some? (store/session s "live-hold"))))
  (testing "unknown things"
    (is (nil? (store/run s "run-99")))
    (is (nil? (store/session s "session-99")))
    (is (thrown? Exception (store/claim-session! s "session-99" owner-a (constantly false))))))

(deftest the-memory-store-keeps-the-contract
  (contract (store/memory)))

(deftest the-sqlite-store-keeps-the-contract
  (if sqlite?
    (let [db (temp-db)
          s (store/sqlite {:db db})]
      (try
        (contract s)
        (testing "a second connection sees the same store; retention that does not cover a run keeps it"
          (store/put-session! s {:id "session-reopen" :config config})
          (store/put-run! s {:id "run-reopen" :session "session-reopen" :owner owner-a :started-at "t"})
          (store/finish-run! s "run-reopen" {:snapshot {:run "run-reopen"}})
          (let [s2 (store/sqlite {:db db :retain-days 1})]
            (try
              (is (= 3 (store/next-id! s2 "run")))
              (is (= {:session "session-1" :turns 2} (store/lane s2 ["k" "explain" "/tmp"])))
              (is (= "finished" (:state (store/run s2 "run-reopen"))))
              (finally (store/close! s2)))))
        (testing "only its owner may read it"
          (is (= "rw-------" (java.nio.file.attribute.PosixFilePermissions/toString
                              (java.nio.file.Files/getPosixFilePermissions
                               (.toPath (io/file db)) (make-array java.nio.file.LinkOption 0))))))
        (finally (store/close! s))))
    (println "skipping the-sqlite-store-keeps-the-contract: needs Babashka with pod-sqlite on the PATH")))

(deftest an-sqlite-store-reopened-with-retention-forgets-old-runs
  (if sqlite?
    (let [db (temp-db)
          s (store/sqlite {:db db})]
      (store/put-session! s {:id "session-1" :config config :created-at long-ago})
      (store/put-run! s {:id "run-1" :session "session-1" :owner owner-a :started-at "t"})
      (store/finish-run! s "run-1" {:snapshot {:run "run-1"}})
      (store/put-session! s {:id "old-orphan" :config config :created-at long-ago})
      (store/put-session! s {:id "old-held" :config config :created-at long-ago})
      (store/claim-session! s "old-held" owner-a (constantly false))
      (store/put-session! s {:id "new-orphan" :config config})
      (store/close! s)
      (let [f #(@(requiring-resolve 'clajent.internal.sqlite/f) "pod-sqlite" %)
            conn ((f :open) db)]
        ((f :execute!) conn "update runs set finished_at = ?" [long-ago])
        ((f :close!) conn))
      (let [s2 (store/sqlite {:db db :retain-days 1})]
        (try
          (is (nil? (store/run s2 "run-1")) "an old finished run is removed")
          (is (nil? (store/session s2 "session-1")) "and its session, now without runs, which is old")
          (is (nil? (store/session s2 "old-orphan")))
          (is (some? (store/session s2 "old-held")))
          (is (some? (store/session s2 "new-orphan")))
          (finally (store/close! s2)))))
    (println "skipping an-sqlite-store-reopened-with-retention-forgets-old-runs: needs Babashka with pod-sqlite on the PATH")))

(deftest an-sqlite-store-from-an-earlier-release-is-upgraded
  (if sqlite?
    (let [db (temp-db)
          f #(@(requiring-resolve 'clajent.internal.sqlite/f) "pod-sqlite" %)
          conn ((f :open) db)]
      ;; the runs table as releases before the recipe column made it
      ((f :execute-batch!) conn "create table runs (
         id text primary key, session text not null, provider text, owner text, state text not null,
         started_at text, finished_at text, snapshot text, affinity text);
       create table sessions (
         id text primary key, config text not null, native_id text, native_run text,
         last_run text, context_tokens integer, holder_owner text, holder_run text);
       insert into sessions (id, config) values ('session-1', '{:provider :claude}');
       insert into runs (id, session, provider, state, started_at, finished_at, snapshot)
         values ('run-1', 'session-1', 'claude', 'finished', 't', '2100-01-01T00:00:00Z', '{:run \"run-1\"}')")
      ((f :close!) conn)
      (let [s (store/sqlite {:db db})
            s2 (store/sqlite {:db db})]
        (try
          (is (= {:run "run-1"} (:snapshot (store/run s "run-1"))) "earlier runs stay")
          (is (not (contains? (store/run s "run-1") :recipe)))
          (is (nil? (:created-at (store/session s "session-1"))) "earlier sessions have no creation time")
          (store/put-session! s {:id "session-2" :config config})
          (store/put-run! s {:id "run-2" :session "session-2" :provider :claude :owner owner-a
                             :started-at "t" :recipe {:name "review" :target "default"}})
          (is (= {:name "review" :target "default"} (:recipe (store/run s2 "run-2")))
              "a second connection, opened on the upgraded file, reads it")
          (finally (store/close! s) (store/close! s2)))))
    (println "skipping an-sqlite-store-from-an-earlier-release-is-upgraded: needs Babashka with pod-sqlite on the PATH")))

(defn- shared-limit
  "Two engines on store s, limited to two runs between them, cannot exceed it."
  [s]
  (let [a (eng s :max-running {:total 2})
        b (eng s :max-running {:total 2})
        results (mapv #(deref % 20000 :timeout)
                      (doall (for [g [a b a b a b]]
                               (future (try {:engine g :run (:run (spawn g "sleep 3"))}
                                            (catch clojure.lang.ExceptionInfo ex ex))))))
        started (filter :run results)
        refused (filter #(instance? clojure.lang.ExceptionInfo %) results)]
    (try
      (is (not-any? #{:timeout} results))
      (is (= 2 (count started)))
      (is (= 4 (count refused)))
      (is (every? #(= (sort (map :run started)) (:runs (ex-data %))) refused))
      (is (= 2 (:running (first (filter #(= "claude" (:provider %)) (:providers (e/status b)))))))
      (testing "a queued spawn starts when a run of the other engine ends"
        (let [[x y] started
              waiting (if (= a (:engine x)) b a)
              q (spawn waiting "queued" :queue true)]
          (is (= "queued" (:state q)))
          (e/interrupt (:engine x) (:run x))
          (is (:condition-met (e/wait waiting [(:run q)] {:timeout-ms 15000})))
          (e/interrupt (:engine y) (:run y))))
      (finally (e/close! a) (e/close! b)))))

(deftest engines-share-run-limits-in-a-memory-store
  (shared-limit (store/memory)))

(deftest engines-share-run-limits-in-an-sqlite-store
  (if sqlite?
    (let [s (store/sqlite {:db (temp-db)})]
      (try (shared-limit s) (finally (store/close! s))))
    (println "skipping engines-share-run-limits-in-an-sqlite-store: needs Babashka with pod-sqlite on the PATH")))

(deftest slots-count-and-ignore-dead-owners
  (let [s (store/memory)
        alive (constantly true)
        owner {:pid 1}]
    (is (nil? (store/claim-slot! s "run-1" :claude owner {:total 1} alive)))
    (is (= {:scope :total :limit 1 :count 1 :ids ["run-1"]}
           (store/claim-slot! s "run-2" :claude owner {:total 1} alive)))
    (is (nil? (store/claim-slot! s "run-2" :claude owner {:total 1} (constantly false))))
    (store/release-slot! s "run-1")
    (is (= [{:id "run-2" :provider :claude}] (store/live-runs s alive)))))

(deftest independent-sqlite-connections-never-exceed_a_total_limit
  (if sqlite?
    (let [db (temp-db)
          s1 (store/sqlite {:db db})
          s2 (store/sqlite {:db db})
          limit 2
          g1 (eng s1 :max-running {:total limit})
          g2 (eng s2 :max-running {:total limit})
          live #(count (store/live-runs s1 (fn [o] (not= o dead-owner))))
          peak (atom 0)
          watching (atom true)
          watcher (future (while @watching (swap! peak max (live)) (Thread/sleep 5)))
          admitted (atom [])
          attempt (fn [g] (try (let [snap (spawn g "hi")] (swap! admitted conj snap) snap)
                               (catch clojure.lang.ExceptionInfo _ nil)))]
      (try
        (testing "racing claims and slot-to-run transfer, then finishing"
          (doseq [_ (range 3)]
            (let [fs (doall (for [n (range 8)] (future (attempt (if (even? n) g1 g2)))))
                  snaps (keep deref fs)]
              (is (<= (count snaps) limit))
              (doseq [snap snaps] (e/wait (if (store/run s1 (:run snap)) g1 g2) [(:run snap)] {:timeout-ms 20000}))
              (is (= 0 (live))))))
        (testing "lost-owner cleanup under the limit"
          (store/claim-slot! s1 "run-dead" :claude dead-owner {:total limit} (constantly true))
          (let [fs (doall (for [n (range 6)] (future (attempt (if (even? n) g1 g2)))))
                snaps (keep deref fs)]
            (is (<= (count snaps) limit))
            (doseq [snap snaps] (e/wait g1 [(:run snap)] {:timeout-ms 20000}))))
        (testing "slots of a dead owner are cleaned up while another engine races"
          (dotimes [n 4] (store/claim-slot! s1 (str "ghost-" n) :claude dead-owner {} (constantly true)))
          (let [cleaner (future (store/mark-lost! s2 (fn [o] (not= o dead-owner)) (fn [r] {:run (:id r)})))
                fs (doall (for [_ (range 6)] (future (attempt g1))))]
            @cleaner
            (doseq [snap (keep deref fs)] (e/wait g1 [(:run snap)] {:timeout-ms 20000}))
            (is (empty? (store/live-runs s1 (fn [o] (not= o dead-owner)))))))
        (is (<= @peak limit) "the live count never exceeded the limit")
        (finally
          (reset! watching false) @watcher
          (e/close! g1) (e/close! g2)
          (store/close! s1) (store/close! s2))))
    (println "skipping independent-sqlite-connections: needs Babashka with pod-sqlite on the PATH")))
