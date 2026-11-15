(ns clajent.mcp.store-test
  "Engines sharing a store, and the store contract. The SQLite store's tests
  need Babashka with pod-sqlite on the PATH and are skipped elsewhere."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clajent.mcp.engine :as e]
            [clajent.internal.sqlite]
            [clajent.mcp.store :as store]
            [clajent.mcp.worker :as worker]))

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
        (testing "and can be interrupted there"
          (let [snap (e/interrupt b (:run slow))]
            (is (= "confirmed" (:settlement snap)))
            (is (= "finished" (:state snap)))
            (is (= "cancelled" (:outcome snap)))
            (is (= {:pid (:pid (:owner @b))} (get-in snap [:cancellation :by])))))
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

(defn- cross-interrupt
  "Interrupting runs of another engine sharing store s."
  [s]
  (let [a (eng s)
        b (eng s)]
    (try
      (testing "a request racing completion keeps the actual result"
        (let [x (spawn a "hello")]
          (done a x)
          (is (nil? (store/request-cancel! s (:run x) (:owner @b))))
          (is (= "succeeded" (:outcome (e/interrupt b (:run x)))))
          (is (nil? (:cancellation (store/run s (:run x)))))))
      (testing "repeated requests keep the first requester"
        (let [x (spawn a "sleep 2")
              first-req (store/request-cancel! s (:run x) {:pid 1 :instance "first"})
              again (store/request-cancel! s (:run x) {:pid 2 :instance "second"})]
          (is (= {:pid 1 :instance "first"} (:by first-req)))
          (is (= first-req again))
          (is (= {:pid 1} (get-in (e/inspect b (:run x)) [:cancellation :by])))
          (is (= first-req (:cancellation (store/run s (:run x)))))
          (let [snap (done a x)]
            (is (= "cancelled" (:outcome snap)))
            (is (= {:pid 1} (get-in snap [:cancellation :by]))))
          (is (= {:pid 1} (get-in (first (e/runs b {:all-projects true :limit 50})) [:cancellation :by]))
              "the run summary has it too")))
      (testing "unconfirmed when the owner does not settle in time"
        (with-redefs [e/cancel-poll-ms 60000
                      e/interrupt-settle-ms 200]
          ;; a new engine: its poller starts under the slow poll
          (let [slow (eng s)
                x (spawn slow "sleep 2")
                snap (e/interrupt b (:run x))]
            (is (= "unconfirmed" (:settlement snap)))
            (is (= "running" (:state snap)))
            (is (:cancellation snap))
            (done slow x)
            (e/close! slow))))
      (testing "an old owner, without the control version, is refused"
        (let [old {:pid (:pid (:owner @a)) :started (:started (:owner @a))}
              sid "session-old"]
          (store/put-session! s {:id sid :config {:provider :claude :cwd cwd}})
          (store/put-run! s {:id "run-old" :session sid :provider :claude :owner old
                             :started-at (str (java.time.Instant/now))})
          (is (thrown-with-msg? Exception #"does not take cancellation requests" (e/interrupt b "run-old")))
          (is (nil? (:cancellation (store/run s "run-old"))))
          (store/finish-run! s "run-old" {:snapshot {:run "run-old" :state "finished" :outcome "succeeded"}})))
      (finally (e/close! a) (e/close! b)))))

(deftest engines-interrupt-across-a-memory-store
  (cross-interrupt (store/memory)))

(deftest engines-interrupt-across-an-sqlite-store
  (if sqlite?
    (let [s (store/sqlite {:db (temp-db)})]
      (try (cross-interrupt s) (finally (store/close! s))))
    (println "skipping engines-interrupt-across-an-sqlite-store: needs Babashka with pod-sqlite on the PATH")))

(defn- gate-file []
  (str (.toFile (java.nio.file.Files/createTempDirectory "gate" (make-array java.nio.file.attribute.FileAttribute 0))) "/gate"))

(defn- independent-connections
  "Cancellation across two connections to one file, sa and sb, each with its own engine."
  [sa sb]
  (let [owner-b {:pid 2 :instance "b" :control e/control-version}]
    (testing "a request made on one connection is seen by the other engine's poller"
      (with-redefs [e/cancel-poll-ms 50]
        (let [a (eng sa)]
          (try
            (let [x (spawn a "sleep 20")]
              (is (some? (store/request-cancel! sb (:run x) owner-b)))
              (let [snap (done a x)]
                (is (= "cancelled" (:outcome snap)))
                (is (= {:pid 2} (get-in snap [:cancellation :by])))))
            (finally (e/close! a))))))
    (testing "requesters racing keep the first, and a completion that wins keeps the result"
      (let [gate (gate-file)]
        (with-redefs [e/cancel-poll-ms 600000]
          (let [a (eng sa)]
            (try
              (let [x (spawn a (str "gate " gate))
                    latch (java.util.concurrent.CountDownLatch. 1)
                    ask (fn [st by] (future (.await latch) (store/request-cancel! st (:run x) by)))
                    fs [(ask sa {:pid 11}) (ask sb {:pid 12}) (ask sa {:pid 13}) (ask sb {:pid 14})]]
                (.countDown latch)
                (let [made (mapv #(deref % 10000 ::timeout) fs)
                      stored (:cancellation (store/run sb (:run x)))]
                  (is (apply = made) "every requester is told the first request")
                  (is (= (first made) stored))
                  (spit gate "go")
                  (let [snap (done a x)]
                    (is (= "succeeded" (:outcome snap)))
                    (is (= (:id stored) (get-in snap [:cancellation :id])))
                    (is (= stored (:cancellation (store/run sa (:run x))))))))
              (finally (spit gate "go") (e/close! a)))))))
    (testing "a request racing finish-run! leaves a consistent row"
      (store/put-session! sa {:id "session-race" :config {:provider :claude :cwd cwd}})
      (dotimes [i 15]
        (let [rid (str "run-race-" i)
              _ (store/put-run! sa {:id rid :session "session-race" :provider :claude :owner (:owner @(eng sa))
                                    :started-at (str (java.time.Instant/now))})
              latch (java.util.concurrent.CountDownLatch. 1)
              req (future (.await latch) (store/request-cancel! sb rid owner-b))
              fin (future (.await latch)
                          (store/finish-run! sa rid {:snapshot {:run rid :state "finished" :outcome "succeeded"}}))]
          (.countDown latch)
          (let [made (deref req 10000 ::timeout)]
            (is (not= ::timeout (deref fin 10000 ::timeout)))
            (let [row (store/run sa rid)]
              (is (= "finished" (:state row)))
              (is (= {:run rid :state "finished" :outcome "succeeded"} (:snapshot row)))
              (is (= made (:cancellation row)) "the row has the request exactly when it was told so"))))))))

(deftest independent-sqlite-connections-share-cancellation
  (if sqlite?
    (let [db (temp-db)
          sa (store/sqlite {:db db})
          sb (store/sqlite {:db db})]
      (try (independent-connections sa sb)
           (finally (store/close! sa) (store/close! sb))))
    (println "skipping independent-sqlite-connections-share-cancellation: needs Babashka with pod-sqlite on the PATH")))

(deftest independent-sqlite-connections-share-cancellation-after-an-upgrade
  (if sqlite?
    (let [db (temp-db)
          f #(@(requiring-resolve 'clajent.internal.sqlite/f) "pod-sqlite" %)
          conn ((f :open) db)]
      ;; the runs table as releases before the cancellation column made it
      ((f :execute-batch!) conn "create table runs (
         id text primary key, session text not null, provider text, owner text, state text not null,
         started_at text, finished_at text, snapshot text, affinity text);
       create table sessions (
         id text primary key, config text not null, native_id text, native_run text,
         last_run text, context_tokens integer, holder_owner text, holder_run text)")
      ((f :close!) conn)
      (let [sa (store/sqlite {:db db})
            sb (store/sqlite {:db db})]
        (try (independent-connections sa sb)
             (finally (store/close! sa) (store/close! sb)))))
    (println "skipping independent-sqlite-connections-share-cancellation-after-an-upgrade: needs Babashka with pod-sqlite on the PATH")))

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

(deftest two-connections-upgrade-one-earlier-database-together
  (if sqlite?
    (let [db (temp-db)
          f #(@(requiring-resolve 'clajent.internal.sqlite/f) "pod-sqlite" %)
          conn ((f :open) db)]
      ((f :execute-batch!) conn "create table runs (
         id text primary key, session text not null, provider text, owner text, state text not null,
         started_at text, finished_at text, snapshot text, affinity text);
       create table sessions (
         id text primary key, config text not null, native_id text, native_run text,
         last_run text, context_tokens integer, holder_owner text, holder_run text);
       insert into sessions (id, config) values ('session-1', '{:provider :claude :cwd \"/p/app\"}');
       insert into runs (id, session, provider, state, started_at, finished_at, snapshot)
         values ('run-1', 'session-1', 'claude', 'finished', 't', '2100-01-01T00:00:00Z', '{:run \"run-1\"}')")
      ((f :close!) conn)
      (let [latch (java.util.concurrent.CountDownLatch. 1)
            open (fn [] (future (.await latch) (store/sqlite {:db db})))
            a (open)
            b (open)]
        (.countDown latch)
        (let [sa (deref a 60000 ::timeout)
              sb (deref b 60000 ::timeout)]
          (try
            (is (not= ::timeout sa))
            (is (not= ::timeout sb))
            (is (= {:id "run-1" :session "session-1" :provider :claude :owner nil :state "finished" :started-at "t"
                    :finished-at "2100-01-01T00:00:00Z" :snapshot {:run "run-1"}
                    :cwd "/p/app" :project-cwd "/p/app"}
                   (store/run sa "run-1"))
                "the backfill is there")
            (is (= ["run-1"] (mapv :id (store/runs sb {:cwd "/p/app"}))))
            (let [check ((f :open) db)
                  cols (fn [table] (mapv :name ((f :query) check (str "pragma table_info(" table ")"))))]
              (is (= 1 (count (filter #{"cwd"} (cols "runs")))))
              (is (= 1 (count (filter #{"created_at"} (cols "sessions")))))
              ((f :close!) check))
            (finally
              (when (not= ::timeout sa) (store/close! sa))
              (when (not= ::timeout sb) (store/close! sb)))))))
    (println "skipping two-connections-upgrade-one-earlier-database-together: needs Babashka with pod-sqlite on the PATH")))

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

(defn- max-concurrency
  "The most provider processes that ran at once, from the start and end lines
  the fake provider appends to log (see the events prompt)."
  [log]
  (->> (str/split-lines (slurp log))
       (map #(first (str/split % #" ")))
       (reductions (fn [n k] (if (= "start" k) (inc n) (dec n))) 0)
       (reduce max 0)))

(defn- log-lines [log kind]
  (if (.exists (io/file log))
    (filter #(str/starts-with? % (str kind " ")) (str/split-lines (slurp log)))
    []))

(defn- await-true [f]
  (loop [n 300] (cond (f) true (zero? n) false :else (do (Thread/sleep 50) (recur (dec n))))))

(defn- temp-file [dir name] (str dir "/" name))

(deftest independent-sqlite-connections-never-exceed_a_total_limit
  (if sqlite?
    (let [dir (.toFile (java.nio.file.Files/createTempDirectory "race" (make-array java.nio.file.attribute.FileAttribute 0)))
          db (str dir "/runs.db")
          log (temp-file dir "events")
          s1 (store/sqlite {:db db})
          s2 (store/sqlite {:db db})
          limit 2
          g1 (eng s1 :max-running {:total limit})
          g2 (eng s2 :max-running {:total limit})
          live #(count (store/live-runs s1 (fn [o] (not= o dead-owner))))
          attempt (fn [g] (try (spawn g "hi") (catch clojure.lang.ExceptionInfo _ nil)))
          waiting (fn [snaps] (doseq [snap snaps] (e/wait g1 [(:run snap)] {:timeout-ms 20000})))]
      (try
        (testing "racing claims while the processes are held: exactly the limit is admitted"
          (doseq [round (range 3)]
            (let [gate (temp-file dir (str "gate-" round))
                  fs (doall (for [n (range 8)]
                              (future (try (spawn (if (even? n) g1 g2) (str "events " log " gate " gate))
                                           (catch clojure.lang.ExceptionInfo ex ex)))))
                  results (mapv #(deref % 20000 :timeout) fs)
                  started (remove #(or (= :timeout %) (instance? clojure.lang.ExceptionInfo %)) results)]
              (is (= limit (count started)))
              (is (= limit (live)))
              (is (await-true #(= (* limit (inc round)) (count (log-lines log "start")))))
              (spit gate "go")
              (doseq [snap started] (e/wait g1 [(:run snap)] {:timeout-ms 20000}))
              (is (await-true #(= 0 (live)))))))
        (testing "queued spawns start in order, each once, within the limit"
          (let [gate (temp-file dir "gate-queue")
                held (doall (for [n (range limit)] (spawn g2 (str "events " log " gate " gate " label held" n))))
                queued (doall (for [n (range 4)] (spawn g1 (str "events " log " label q" n) :queue true)))]
            (is (every? #(= "queued" (:state %)) queued))
            (is (= 4 (:queued (first (:providers (e/status g1))))))
            (spit gate "go")
            (let [snaps (mapv #(first (:runs (e/wait g1 [(:run %)] {:timeout-ms 30000}))) queued)
                  at (mapv #(java.time.Instant/parse (:started-at %)) snaps)]
              (is (every? #(= "succeeded" (:outcome %)) snaps))
              (is (= at (sort at)) "they started oldest first")
              (doseq [n (range 4)]
                (is (= 1 (count (filter #(str/ends-with? % (str " q" n)) (log-lines log "start")))) "each started once")))
            (waiting held)))
        (testing "lost-owner cleanup under the limit"
          (store/claim-slot! s1 "run-dead" :claude dead-owner {:total limit} (constantly true))
          (let [fs (doall (for [n (range 6)] (future (attempt (if (even? n) g1 g2)))))]
            (waiting (keep deref fs))))
        (testing "slots of a dead owner are cleaned up while another engine races"
          (dotimes [n 4] (store/claim-slot! s1 (str "ghost-" n) :claude dead-owner {} (constantly true)))
          (let [cleaner (future (store/mark-lost! s2 (fn [o] (not= o dead-owner)) (fn [r] {:run (:id r)})))
                fs (doall (for [_ (range 6)] (future (attempt g1))))]
            @cleaner
            (waiting (keep deref fs))
            (is (empty? (store/live-runs s1 (fn [o] (not= o dead-owner)))))))
        (is (<= (max-concurrency log) limit) "the processes never ran more than the limit at once")
        (finally
          (e/close! g1) (e/close! g2)
          (store/close! s1) (store/close! s2))))
    (println "skipping independent-sqlite-connections: needs Babashka with pod-sqlite on the PATH")))

(deftest independent-sqlite-connections-never-exceed-a-provider-limit
  (if sqlite?
    (let [dir (.toFile (java.nio.file.Files/createTempDirectory "race" (make-array java.nio.file.attribute.FileAttribute 0)))
          db (str dir "/runs.db")
          log (temp-file dir "events")
          s1 (store/sqlite {:db db})
          s2 (store/sqlite {:db db})
          limits {:per-provider {:claude 2}}
          g1 (eng s1 :max-running limits)
          g2 (eng s2 :max-running limits)]
      (try
        (let [gate (temp-file dir "gate")
              fs (doall (for [n (range 8)]
                          (future (try (spawn (if (even? n) g1 g2) (str "events " log " gate " gate))
                                       (catch clojure.lang.ExceptionInfo ex ex)))))
              results (mapv #(deref % 20000 :timeout) fs)
              started (remove #(or (= :timeout %) (instance? clojure.lang.ExceptionInfo %)) results)
              refused (filter #(instance? clojure.lang.ExceptionInfo %) results)]
          (is (= 2 (count started)))
          (is (= 6 (count refused)))
          (is (every? #(re-find #"claude run limit reached: 2 running of 2" (ex-message %)) refused))
          (is (await-true #(= 2 (count (log-lines log "start")))))
          (spit gate "go")
          (doseq [snap started] (e/wait g1 [(:run snap)] {:timeout-ms 30000}))
          (is (= 2 (max-concurrency log))))
        (finally
          (e/close! g1) (e/close! g2)
          (store/close! s1) (store/close! s2))))
    (println "skipping independent-sqlite-connections-provider-limit: needs Babashka with pod-sqlite on the PATH")))

(defn- slot-transfers
  "While a run's slot becomes its running row, a reader on another connection
  to the same store never counts neither, and never both."
  [writer reader]
  (let [owner {:pid 1}
        alive (constantly true)
        stop (atom false)
        inflight (atom nil) ; the iteration whose put-run! is under way, else nil
        counts (atom {:gaps 0 :doubles 0})
        watcher (future (while (not @stop)
                          (let [before @inflight
                                n (count (filter #(= "run-t" (:id %)) (store/live-runs reader alive)))]
                            ;; a gap only if the same iteration was in flight before and after the read
                            (when (and before (= before @inflight) (zero? n)) (swap! counts update :gaps inc))
                            (when (< 1 n) (swap! counts update :doubles inc)))))]
    (store/put-session! writer {:id "session-t" :config config})
    (dotimes [i 60]
      (store/claim-slot! writer "run-t" :claude owner {} alive)
      (reset! inflight i)
      (store/put-run! writer {:id "run-t" :session "session-t" :provider :claude :owner owner :started-at "t"})
      (reset! inflight nil)
      (store/finish-run! writer "run-t" {:snapshot {:run "run-t"}})
      (store/forget-runs! writer "2100-01-01T00:00:00Z"))
    (reset! stop true)
    @watcher
    (is (= {:gaps 0 :doubles 0} @counts))))

(deftest live-counts-read-slots-and-running-rows-together
  (testing "memory"
    (let [s (store/memory)] (slot-transfers s s)))
  (if sqlite?
    (let [db (str (.toFile (java.nio.file.Files/createTempDirectory "live" (make-array java.nio.file.attribute.FileAttribute 0))) "/runs.db")
          w (store/sqlite {:db db})
          r (store/sqlite {:db db})]
      (try (testing "sqlite" (slot-transfers w r))
           (finally (store/close! w) (store/close! r))))
    (println "skipping live-counts-read-slots-and-running-rows-together (sqlite): needs Babashka with pod-sqlite on the PATH")))

;; Listing runs

(def ^:private plain {:provider :claude :cwd "/p/app"})
(def ^:private in-worktree {:provider :claude :cwd "/p/app.worktrees/w"
                            :worktree {:repo "/p/app" :path "/p/app.worktrees/w" :branch "agent/w"}})
(def ^:private neighbour {:provider :claude :cwd "/p/application"})
(def ^:private nested {:provider :claude :cwd "/p/app/sub"})

(defn- add-run!
  "Record a run of a session with config, started at t."
  [s id sid config t & [recipe]]
  (when-not (store/session s sid) (store/put-session! s {:id sid :config config}))
  (store/put-run! s (merge (store/execution-dirs config)
                           {:id id :session sid :provider :claude :owner owner-a :started-at t}
                           (when recipe {:recipe recipe}))))

(defn- ids [rs] (mapv :id rs))

(defn- listing [s]
  (add-run! s "run-2" "session-1" plain "2030-01-01T00:00:02Z" {:name "review" :target "7"})
  (add-run! s "run-9" "session-2" in-worktree "2030-01-01T00:00:05Z" {:name "implement"})
  (add-run! s "run-10" "session-3" neighbour "2030-01-01T00:00:05Z")
  (add-run! s "run-11" "session-4" nested "2030-01-01T00:00:01.5Z")
  (add-run! s "run-12" "session-5" plain "2030-01-01T00:00:01Z")
  (store/finish-run! s "run-2" {:snapshot {:run "run-2" :outcome "succeeded"}})
  (testing "newest first, ties by the number of the run id, not its text"
    (is (= ["run-10" "run-9" "run-2" "run-11" "run-12"] (ids (store/runs s {})))))
  (testing "start times order as instants, not text"
    (add-run! s "run-13" "session-6" plain "2030-01-01T00:00:00.5Z")
    (add-run! s "run-14" "session-6" plain "2030-01-01T00:00:00Z")
    (is (= ["run-13" "run-14"] (take-last 2 (ids (store/runs s {}))))
        "00.5Z is after 00Z though it sorts before it as text"))
  (testing "state"
    (is (= ["run-2"] (ids (store/runs s {:state "finished"}))))
    (is (= ["run-10" "run-9" "run-11" "run-12" "run-13" "run-14"] (ids (store/runs s {:state "running"}))))
    (is (= 6 (count (store/runs s {:state #{"starting" "running"}}))))
    (is (= 7 (count (store/runs s {:state ["running" "finished"]})))))
  (testing "a finished run has its finish time, a running one has none"
    (let [done (first (store/runs s {:state "finished"}))]
      (is (string? (:finished-at done)))
      (is (= (:finished-at done) (:finished-at (store/run s "run-2"))))
      (is (= {:run "run-2" :outcome "succeeded"} (:snapshot done))))
    (is (not (contains? (store/run s "run-9") :finished-at))))
  (testing "rows carry what they were recorded with"
    (is (= {:id "run-9" :session "session-2" :provider :claude :owner owner-a :state "running"
            :started-at "2030-01-01T00:00:05Z" :recipe {:name "implement"}
            :cwd "/p/app.worktrees/w" :project-cwd "/p/app"}
           (first (store/runs s {:recipe "implement"})))))
  (testing "cwd is the execution directory, by path components"
    (is (= ["run-9"] (ids (store/runs s {:cwd "/p/app.worktrees"}))))
    (is (= #{"run-2" "run-11" "run-12" "run-13" "run-14"} (set (ids (store/runs s {:cwd "/p/app"}))))
        "/p/app holds /p/app/sub but not /p/application or /p/app.worktrees")
    (is (= ["run-11"] (ids (store/runs s {:cwd "/p/app/sub"}))))
    (is (= ["run-11"] (ids (store/runs s {:cwd "/p/app/sub/"}))) "a trailing slash does not matter")
    (is (= ["run-10"] (ids (store/runs s {:cwd "/p/application"}))))
    (is (empty? (store/runs s {:cwd "/p/ap"})) "a prefix of a component is not a parent")
    (is (= 7 (count (store/runs s {:cwd "/"}))) "the root holds everything"))
  (testing "project covers a checkout's worktrees and subdirectories"
    (is (= #{"run-2" "run-9" "run-11" "run-12" "run-13" "run-14"} (set (ids (store/runs s {:project "/p/app"})))))
    (is (= ["run-10"] (ids (store/runs s {:project "/p/application"}))))
    (is (empty? (store/runs s {:project "/p/app.worktrees"}))
        "a worktree belongs to its repository, not to the directory beside it")
    (is (= ["run-9"] (ids (store/runs s {:project "/p/app" :cwd "/p/app.worktrees/w"})))))
  (testing "since is the start time, inclusive, compared as an instant"
    (is (= ["run-10" "run-9"] (ids (store/runs s {:since "2030-01-01T00:00:05Z"}))))
    (is (= ["run-10" "run-9" "run-2"] (ids (store/runs s {:since "2030-01-01T00:00:02Z"}))))
    (is (= ["run-10" "run-9" "run-2"] (ids (store/runs s {:since (java.time.Instant/parse "2030-01-01T00:00:01.6Z")}))))
    (is (empty? (store/runs s {:since "2031-01-01T00:00:00Z"}))))
  (testing "recipe matches the name"
    (is (= ["run-2"] (ids (store/runs s {:recipe "review"}))))
    (is (empty? (store/runs s {:recipe "rev"}))))
  (testing "limit keeps the newest"
    (is (= ["run-10" "run-9"] (ids (store/runs s {:limit 2}))))
    (is (= ["run-9"] (ids (store/runs s {:limit 1 :project "/p/app"})))))
  (testing "filters combine"
    (is (= ["run-11"] (ids (store/runs s {:state "running" :project "/p/app" :since "2030-01-01T00:00:01Z"
                                          :cwd "/p/app" :limit 1}))))
    (is (= ["run-11" "run-12"] (ids (store/runs s {:state "running" :project "/p/app" :since "2030-01-01T00:00:01Z"
                                                   :cwd "/p/app"}))))
    (is (empty? (store/runs s {:state "finished" :project "/p/application"}))))
  (testing "an unreadable start time still lists, last, and never matches since"
    (add-run! s "run-15" "session-6" plain "t")
    (is (= "run-15" (last (ids (store/runs s {})))))
    (is (not (some #{"run-15"} (ids (store/runs s {:since "2000-01-01T00:00:00Z"})))))))

(deftest the-memory-store-lists-runs
  (listing (store/memory)))

(deftest the-sqlite-store-lists-runs
  (if sqlite?
    (let [s (store/sqlite {:db (temp-db)})]
      (try (listing s) (finally (store/close! s))))
    (println "skipping the-sqlite-store-lists-runs: needs Babashka with pod-sqlite on the PATH")))

(deftest the-sqlite-store-lists-one-snapshot
  (if sqlite?
    (let [db (temp-db)
          s (store/sqlite {:db db})
          other (store/sqlite {:db db})
          real-f @(requiring-resolve 'clajent.internal.sqlite/f)
          fired (atom false)]
      (try
        (add-run! s "run-1" "session-1" plain "2030-01-01T00:00:01Z")
        (add-run! s "run-2" "session-1" plain "2030-01-01T00:00:02Z")
        (add-run! s "run-3" "session-1" plain "2030-01-01T00:00:03Z")
        (store/finish-run! s "run-1" {:snapshot {:run "run-1"}})
        (store/put-session! s {:id "session-2" :config config})
        ;; between selecting the ids and reading the rows, another connection
        ;; finishes one run and forgets another
        (with-redefs [clajent.internal.sqlite/f (fn [pod fname]
                                 (let [g (real-f pod fname)]
                                   (if (= :query fname)
                                     (fn [conn sql & more]
                                       (let [r (apply g conn sql more)]
                                         (when (and (re-find #"select id, started_at" sql) (not @fired))
                                           (reset! fired true)
                                           (store/finish-run! other "run-3" {:snapshot {:run "run-3"}})
                                           (store/forget-runs! other "2100-01-01T00:00:00Z"))
                                         r))
                                     g)))]
          (let [rows (store/runs s {:state "running"})]
            (is @fired)
            (is (= ["run-3" "run-2"] (mapv :id rows)) "the ids and rows come from one snapshot")
            (is (every? #(= "running" (:state %)) rows))))
        (is (= ["run-2"] (ids (store/runs s {:state "running"}))) "later reads see the changes")
        (finally (store/close! s) (store/close! other))))
    (println "skipping the-sqlite-store-lists-one-snapshot: needs Babashka with pod-sqlite on the PATH")))

(defn- lose-contract [s]
  (store/put-session! s {:id "session-1" :config config})
  (store/put-session! s {:id "session-2" :config config})
  (store/claim-session! s "session-1" owner-a (constantly false))
  (store/put-run! s {:id "run-1" :session "session-1" :owner owner-a :started-at "2030-01-01T00:00:00Z"})
  (store/finish-run! s "run-1" {:snapshot {:run "run-1"} :native-id "n1" :context-tokens 5})
  (store/claim-session! s "session-1" owner-a (constantly false))
  (store/put-run! s {:id "run-2" :session "session-1" :owner owner-a :started-at "2030-01-01T00:00:01Z"})
  (store/claim-session! s "session-2" owner-b (constantly false))
  (store/put-run! s {:id "run-3" :session "session-2" :owner owner-b :started-at "2030-01-01T00:00:02Z"})
  (testing "a guard on the owner: another owner's claim changes nothing"
    (is (false? (store/lose-run! s "run-2" owner-b {:run "run-2" :outcome "lost"})))
    (is (= "running" (:state (store/run s "run-2")))))
  (testing "a run that is running is finished as lost, and releases its own hold only"
    (is (true? (store/lose-run! s "run-2" owner-a {:run "run-2" :outcome "lost"})))
    (is (= {:run "run-2" :outcome "lost"} (:snapshot (store/run s "run-2"))))
    (is (string? (:finished-at (store/run s "run-2"))))
    (is (nil? (:holder (store/session s "session-1"))))
    (is (= owner-b (:owner (:holder (store/session s "session-2")))) "another session's hold stays"))
  (testing "session history is left as it was"
    (is (= {:last-run "run-1" :native-id "n1" :native-run "run-1" :context-tokens 5}
           (select-keys (store/session s "session-1") [:last-run :native-id :native-run :context-tokens]))))
  (testing "a second loss, or the loss of a finished run, does nothing"
    (is (false? (store/lose-run! s "run-2" owner-a {:run "run-2" :outcome "again"})))
    (is (false? (store/lose-run! s "run-1" owner-a {:run "run-1" :outcome "lost"})))
    (is (= {:run "run-1"} (:snapshot (store/run s "run-1"))))
    (is (false? (store/lose-run! s "run-404" owner-a {}))))
  (testing "a hold taken since by a newer run survives the loss of an older one"
    (store/put-run! s {:id "run-4" :session "session-1" :owner owner-a :started-at "2030-01-01T00:00:03Z"})
    (store/claim-session! s "session-1" owner-a (constantly true))
    (store/put-run! s {:id "run-5" :session "session-1" :owner owner-a :started-at "2030-01-01T00:00:04Z"})
    (is (true? (store/lose-run! s "run-4" owner-a {:run "run-4"})))
    (is (= "run-5" (:run (:holder (store/session s "session-1"))))))
  (testing "startup recovery goes through the same transition"
    (store/mark-lost! s #(not= % owner-b) (fn [r] {:run (:id r) :outcome "lost"}))
    (is (= {:run "run-3" :outcome "lost"} (:snapshot (store/run s "run-3"))))
    (is (nil? (:holder (store/session s "session-2"))))
    (is (= "running" (:state (store/run s "run-5"))))))

(deftest the-memory-store-loses-runs-guarded
  (lose-contract (store/memory)))

(deftest the-sqlite-store-loses-runs-guarded
  (if sqlite?
    (let [s (store/sqlite {:db (temp-db)})]
      (try (lose-contract s) (finally (store/close! s))))
    (println "skipping the-sqlite-store-loses-runs-guarded: needs Babashka with pod-sqlite on the PATH")))

(deftest an-sqlite-store-from-before-listing-is-upgraded-and-backfilled
  (if sqlite?
    (let [db (temp-db)
          f #(@(requiring-resolve 'clajent.internal.sqlite/f) "pod-sqlite" %)
          conn ((f :open) db)]
      ;; runs as the release before the cwd, project_cwd and recipe_name columns made them
      ((f :execute-batch!) conn
       (str "create table sessions (
               id text primary key, config text not null, created_at text, native_id text, native_run text,
               last_run text, context_tokens integer, holder_owner text, holder_run text);
             create table runs (
               id text primary key, session text not null, provider text, owner text, state text not null,
               started_at text, finished_at text, snapshot text, affinity text, recipe text);
             insert into sessions (id, config) values ('session-1', '{:provider :claude :cwd \"/p/app\"}');
             insert into sessions (id, config) values ('session-2', '{:provider :claude :cwd \"/p/app.worktrees/w\" :worktree {:repo \"/p/app\" :path \"/p/app.worktrees/w\" :branch \"agent/w\"}}');
             insert into sessions (id, config) values ('session-3', 'not edn {');
             insert into runs (id, session, state, started_at, recipe)
               values ('run-1', 'session-1', 'running', '2030-01-01T00:00:01Z', '{:name \"review\" :target \"7\"}');
             insert into runs (id, session, state, started_at, finished_at, snapshot)
               values ('run-2', 'session-2', 'finished', '2030-01-01T00:00:02Z', '2030-01-01T00:00:03Z', '{:run \"run-2\"}');
             insert into runs (id, session, state, started_at) values ('run-3', 'session-3', 'running', '2030-01-01T00:00:04Z');
             insert into runs (id, session, state, started_at) values ('run-4', 'session-gone', 'running', '2030-01-01T00:00:05Z')"))
      ((f :close!) conn)
      (let [s (store/sqlite {:db db})
            s2 (store/sqlite {:db db})]
        (try
          (is (= {:cwd "/p/app" :project-cwd "/p/app" :recipe {:name "review" :target "7"}}
                 (select-keys (store/run s "run-1") [:cwd :project-cwd :recipe])))
          (is (= ["run-1"] (ids (store/runs s {:recipe "review"}))))
          (testing "a worktree session's project is its recorded repository"
            (is (= {:cwd "/p/app.worktrees/w" :project-cwd "/p/app"}
                   (select-keys (store/run s "run-2") [:cwd :project-cwd])))
            (is (= ["run-2" "run-1"] (ids (store/runs s2 {:project "/p/app"}))))
            (is (= ["run-2"] (ids (store/runs s2 {:cwd "/p/app.worktrees/w"})))))
          (testing "a run whose session is unreadable or gone is still listed, without a directory"
            (is (= ["run-4" "run-3" "run-2" "run-1"] (ids (store/runs s {}))))
            (is (nil? (:cwd (store/run s "run-3"))))
            (is (nil? (:cwd (store/run s "run-4")))))
          (testing "finish times come from the column"
            (is (= "2030-01-01T00:00:03Z" (:finished-at (store/run s "run-2")))))
          (testing "the upgrade is done once, new runs record their own directories"
            (store/put-session! s {:id "session-5" :config in-worktree})
            (store/put-run! s (merge (store/execution-dirs in-worktree)
                                     {:id "run-5" :session "session-5" :owner owner-a :started-at "2030-01-01T00:00:06Z"
                                      :recipe {:name "implement"}}))
            (is (= ["run-5"] (ids (store/runs s2 {:recipe "implement"}))))
            (is (= ["run-5" "run-2" "run-1"] (ids (store/runs s2 {:project "/p/app"})))))
          (finally (store/close! s) (store/close! s2)))))
    (println "skipping an-sqlite-store-from-before-listing-is-upgraded-and-backfilled: needs Babashka with pod-sqlite on the PATH")))

;; Listing runs through engines

(defn- temp-dir []
  (.getCanonicalPath (.toFile (java.nio.file.Files/createTempDirectory "runs" (make-array java.nio.file.attribute.FileAttribute 0)))))

(defn- engine-listing [s]
  (let [here (eng s :default-cwd cwd)
        gone (eng s :owner dead-owner)
        elsewhere (temp-dir)
        mine (done here (spawn here "one" :recipe {:name "explain" :target "7"}))
        other (done here (spawn here "two" :cwd elsewhere))
        lost-a (spawn gone "sleep 3")
        lost-b (spawn gone "sleep 3")]
    (testing "a dead owner's run reads as finished, not running, in a finished query listed first"
      (is (= "running" (:state (store/run s (:run lost-a)))) "the store still has it running")
      (let [rows (e/runs here {:state "finished"})]
        (is (= #{(:run mine) (:run lost-a) (:run lost-b)} (set (map :run rows))) "both lost runs, whatever was read first")
        (is (= "lost" (:outcome (first (filter #(= (:run lost-a) (:run %)) rows)))))
        (is (= "finished" (:state (store/run s (:run lost-a)))) "recorded in the store")))
    (testing "and not under running, with the limit applied after"
      (let [fresh (spawn gone "sleep 3")]
        (is (= "running" (:state (store/run s (:run fresh)))))
        (is (empty? (e/runs here {:state "running" :limit 1})))
        (is (empty? (e/runs here {:state "active"})))
        (is (= "lost" (:outcome (first (e/runs here {:state "finished" :limit 1})))) "the newest finished row is the lost one")
        (is (= 1 (count (e/runs here {:state "finished" :limit 1}))))))
    (testing "the row is a compact summary"
      (let [row (first (filter #(= (:run mine) (:run %)) (e/runs here {:recipe "explain"})))]
        (is (= {:run (:run mine) :session (:session mine) :state "finished" :provider "claude"
                :recipe {:name "explain" :target "7"} :cwd cwd :project-cwd cwd
                :started-at (:started-at mine) :outcome "succeeded"}
               (dissoc row :finished-at :owner)))
        (is (string? (:finished-at row)))
        (is (integer? (get-in row [:owner :pid])))
        (is (nil? (:result row)))))
    (testing "the engine's project is the default, all-projects removes it"
      (is (not (some #{(:run other)} (map :run (e/runs here {})))))
      (is (some #{(:run other)} (map :run (e/runs here {:all-projects true}))))
      (is (= [(:run other)] (map :run (e/runs here {:project elsewhere}))))
      (is (= [(:run other)] (map :run (e/runs here {:cwd elsewhere :all-projects true})))))
    (testing "without a project, a scope is required"
      (let [bare (eng s)]
        (is (thrown-with-msg? Exception #"all-projects" (e/runs bare {})))
        (is (seq (e/runs bare {:all-projects true})))
        (is (= [(:run other)] (map :run (e/runs bare {:cwd elsewhere}))))
        (is (thrown-with-msg? Exception #"cannot both" (e/runs here {:all-projects true :project cwd})))))
    (testing "a run whose directory is gone is still listed"
      (doseq [f (reverse (file-seq (io/file elsewhere)))] (io/delete-file f true))
      (is (not (.exists (io/file elsewhere))))
      (let [row (first (e/runs here {:project elsewhere}))]
        (is (= (:run other) (:run row)))
        (is (= elsewhere (:cwd row)))))
    (testing "since is the start time"
      (is (= [(:run mine)] (map :run (e/runs here {:since (:started-at mine) :recipe "explain"}))))
      (is (empty? (e/runs here {:since "2999-01-01T00:00:00Z"})))
      (is (thrown-with-msg? Exception #"ISO-8601" (e/runs here {:since "yesterday"}))))
    (testing "bad filters are refused"
      (is (thrown-with-msg? Exception #"state must be" (e/runs here {:state "paused"})))
      (is (thrown-with-msg? Exception #"limit must be" (e/runs here {:limit 501})))
      (is (thrown-with-msg? Exception #"limit must be" (e/runs here {:limit 0}))))
    (done gone lost-a) (done gone lost-b)))

(deftest engines-list-runs-in-a-memory-store
  (engine-listing (store/memory)))

(deftest engines-list-runs-in-an-sqlite-store
  (if sqlite?
    (let [s (store/sqlite {:db (temp-db)})]
      (try (engine-listing s) (finally (store/close! s))))
    (println "skipping engines-list-runs-in-an-sqlite-store: needs Babashka with pod-sqlite on the PATH")))

(deftest an-engine-without-a-store-lists-its-own-runs
  (let [g (e/engine {:default-cwd cwd :execution-options {:binary fake}})
        a (done g (spawn g "one" :recipe {:name "explain"}))
        b (done g (spawn g "please fail"))
        slow (spawn g "sleep 2")]
    (is (= [(:run slow) (:run b) (:run a)] (mapv :run (e/runs g {}))))
    (is (= ["running" "finished" "finished"] (mapv :state (e/runs g {}))))
    (is (= ["succeeded"] (mapv :outcome (e/runs g {:recipe "explain"}))))
    (is (= ["failed"] (mapv :outcome (e/runs g {:state "finished" :limit 1}))))
    (is (every? :finished-at (e/runs g {:state "finished"})))
    (is (= [(:run slow)] (mapv :run (e/runs g {:state "active"}))))
    (is (= cwd (:project-cwd (first (e/runs g {})))))
    (is (empty? (e/runs g {:project (temp-dir)})))
    (is (thrown-with-msg? Exception #"all-projects" (e/runs (e/engine {}) {})))
    (done g slow)))

(deftest runs-default-to-fifty-and-stop-at-five-hundred
  (let [s (store/memory)
        me {:pid (.pid (java.lang.ProcessHandle/current))}
        base (java.time.Instant/parse "2030-01-01T00:00:00Z")]
    (store/put-session! s {:id "session-1" :config config})
    (dotimes [i 520]
      (store/put-run! s {:id (str "run-" (inc i)) :session "session-1" :owner me :provider :claude
                         :started-at (str (.plusSeconds base i))}))
    (let [g (e/engine {:store s})]
      (is (= 50 (count (e/runs g {:all-projects true}))))
      (is (= "run-520" (:run (first (e/runs g {:all-projects true})))))
      (is (= 500 (count (e/runs g {:all-projects true :limit 500}))))
      (is (= 7 (count (e/runs g {:all-projects true :limit 7}))))
      (is (thrown-with-msg? Exception #"1 to 500" (e/runs g {:all-projects true :limit 501}))))))

;; Detached runs: the starting state, the launch ticket and the worker

(defn- starting-contract [s]
  (let [owner {:pid 1 :started "x" :instance "launcher"}
        worker {:pid 2 :started "y" :instance "worker"}
        soon (str (.plusSeconds (java.time.Instant/now) 60))
        spec {:version 1 :prompt "secret prompt"}]
    (store/put-session! s {:id "session-1" :config {:cwd cwd}})
    (is (nil? (store/claim-session! s "session-1" owner (constantly false))))
    (store/put-starting! s {:id "run-1" :session "session-1" :provider :claude :owner owner
                            :started-at (str (java.time.Instant/now))}
                         {:token "t1" :expires-at soon :spec spec})
    (testing "a starting run holds its session, and nothing takes the reservation over"
      (let [h (:holder (store/session s "session-1"))]
        (is (= {:owner owner :run "run-1" :starting true} h))))
    (testing "the run is unfinished, detached, and does not expose its ticket"
      (let [r (store/run s "run-1")]
        (is (= "starting" (:state r)))
        (is (true? (:detached r)))
        (is (= soon (:launch-expires-at r)))
        (is (not (str/includes? (pr-str r) "secret prompt")))
        (is (not (str/includes? (pr-str r) "t1"))))
      (is (= ["run-1"] (map :id (store/runs s {:state "starting"}))))
      (is (= ["run-1"] (map :id (store/live-runs s (constantly false))))))
    (testing "a launching process that is gone does not lose the run or its session"
      (store/mark-lost! s (constantly false) (fn [_] {:lost true}))
      (is (= "starting" (:state (store/run s "run-1"))))
      (is (= "run-1" (:run (:holder (store/session s "session-1"))))))
    (testing "a claim needs the token"
      (is (nil? (store/claim-launch! s "run-1" "wrong" worker)))
      (is (= "starting" (:state (store/run s "run-1")))))
    (testing "an unexpired ticket cannot be expired"
      (is (false? (store/expire-launch! s "run-1" {:x 1}))))
    (testing "the first claim gets the specification; a second gets nothing"
      (is (= spec (store/claim-launch! s "run-1" "t1" worker)))
      (is (nil? (store/claim-launch! s "run-1" "t1" {:pid 3 :instance "late"})))
      (let [r (store/run s "run-1")]
        (is (= "running" (:state r)))
        (is (= worker (:owner r)))
        (is (nil? (:launch-expires-at r))))
      (is (= {:owner worker :run "run-1"} (:holder (store/session s "session-1")))))
    (is (true? (store/finish-run! s "run-1" {:snapshot {:outcome "succeeded"}})))
    (testing "an expired ticket cannot be claimed, and expiring it fails the run"
      (store/claim-session! s "session-1" owner (constantly false))
      (store/put-starting! s {:id "run-2" :session "session-1" :provider :claude :owner owner
                              :started-at (str (java.time.Instant/now))}
                           {:token "t2" :expires-at (str (.minusSeconds (java.time.Instant/now) 1)) :spec spec})
      (is (nil? (store/claim-launch! s "run-2" "t2" worker)))
      (is (true? (store/expire-launch! s "run-2" {:outcome "failed"})))
      (is (nil? (store/claim-launch! s "run-2" "t2" worker)))
      (is (= "finished" (:state (store/run s "run-2"))))
      (is (= {:outcome "failed"} (:snapshot (store/run s "run-2"))))
      (is (nil? (:holder (store/session s "session-1")))))
    (testing "a known launch failure settles only for the launcher"
      (store/claim-session! s "session-1" owner (constantly false))
      (store/put-starting! s {:id "run-3" :session "session-1" :provider :claude :owner owner
                              :started-at (str (java.time.Instant/now))}
                           {:token "t3" :expires-at soon :spec spec})
      (is (false? (store/fail-launch! s "run-3" worker {:outcome "failed"})))
      (is (true? (store/fail-launch! s "run-3" owner {:outcome "failed"})))
      (is (nil? (store/claim-launch! s "run-3" "t3" worker))))
    (testing "a starting run can be asked to cancel before its worker claims it"
      (store/claim-session! s "session-1" owner (constantly false))
      (store/put-starting! s {:id "run-4" :session "session-1" :provider :claude :owner owner
                              :started-at (str (java.time.Instant/now))}
                           {:token "t4" :expires-at soon :spec spec})
      (is (some? (store/request-cancel! s "run-4" owner)))
      (testing "and the claim then refuses, settling the run as cancelled and freeing the session"
        (is (nil? (store/claim-launch! s "run-4" "t4" worker)))
        (let [r (store/run s "run-4")]
          (is (= "finished" (:state r)))
          (is (some? (:cancellation r)))
          (is (= "cancelled" (:outcome (:snapshot r))))
          (is (= "run-4" (:run (:snapshot r)))))
        (is (nil? (store/claim-launch! s "run-4" "t4" worker)))
        (is (nil? (:holder (store/session s "session-1"))))))
    (testing "a reservation the launcher does not hold is refused"
      (store/put-session! s {:id "session-2" :config {:cwd cwd}})
      (is (thrown? Exception (store/put-starting! s {:id "run-5" :session "session-2" :provider :claude :owner owner
                                                     :started-at (str (java.time.Instant/now))}
                                                  {:token "t5" :expires-at soon :spec spec})))
      (is (nil? (store/run s "run-5"))))))

(deftest the-memory-store-keeps-the-starting-contract
  (let [s (store/memory)]
    (is (nil? (store/reopen-spec s)))
    (starting-contract s)))

(deftest the-sqlite-store-keeps-the-starting-contract
  (if sqlite?
    (let [db (temp-db)
          s (store/sqlite {:db db})]
      (try (is (= {:store :sqlite :db db :pod "pod-sqlite"} (store/reopen-spec s)))
           (starting-contract s)
           (finally (store/close! s))))
    (println "skipping the-sqlite-store-keeps-the-starting-contract: needs Babashka with pod-sqlite on the PATH")))

(deftest an-sqlite-store-from-an-earlier-release-gains-the-launch-ticket
  (if sqlite?
    (let [db (temp-db)
          f #(@(requiring-resolve 'clajent.internal.sqlite/f) "pod-sqlite" %)
          conn ((f :open) db)]
      ((f :execute-batch!) conn "create table runs (id text primary key, session text not null, provider text, owner text,
                                  state text not null, started_at text, finished_at text, snapshot text, affinity text, recipe text,
                                  cwd text, project_cwd text, recipe_name text, cancellation text);
                                  create table sessions (id text primary key, config text not null, created_at text, native_id text,
                                  native_run text, last_run text, context_tokens integer, holder_owner text, holder_run text)")
      ((f :close!) conn)
      (let [s (store/sqlite {:db db})]
        (try (starting-contract s)
             (finally (store/close! s)))))
    (println "skipping an-sqlite-store-from-an-earlier-release-gains-the-launch-ticket: needs Babashka with pod-sqlite on the PATH")))

(defn- detached-engine [s launcher & {:as more}]
  (e/engine (merge {:store s :execution-options {:binary fake} :launcher launcher} more)))

(defn- run-worker
  "A stand-in for the separate worker process: run! in a future."
  [ref]
  (future (worker/run! {:reopen (:store ref) :run (:run ref) :token (:token ref)})))

(defn- await-state [g rid state]
  (loop [n 0]
    (let [snap (e/inspect g rid)]
      (cond (= state (:state snap)) snap
            (> n 200) snap
            :else (do (Thread/sleep 50) (recur (inc n)))))))

(defn- detached-run [g prompt]
  (e/spawn g {:provider "claude" :cwd cwd :prompt prompt :detached true}))

(deftest a-detached-run-is-launched-by-reference-and-run-by-the-worker
  (if sqlite?
    (let [s (store/sqlite {:db (temp-db)})
          refs (atom [])
          a (detached-engine s #(swap! refs conj %))]
      (try
        (let [snap (detached-run a "tell me something")
              ref (first @refs)]
          (is (= "starting" (:state snap)))
          (is (true? (:detached snap)))
          (is (= 1 (count @refs)))
          (is (= #{:store :run :token} (set (keys ref))))
          (is (= (:run snap) (:run ref)))
          (is (= (store/reopen-spec s) (:store ref)))
          (is (not (str/includes? (pr-str ref) "tell me something")) "references, not the prompt")
          (is (= "starting" (:state (store/run s (:run snap)))))
          (testing "a starting run is unfinished to wait, runs and inspect"
            (is (false? (:condition-met (e/wait a [(:run snap)] {:timeout-ms 100}))))
            (is (= ["starting"] (map :state (e/runs a {:all-projects true}))))
            (is (= "starting" (:state (e/inspect a (:run snap))))))
          (testing "the session stays reserved, though the launching engine made it"
            (is (thrown-with-msg? Exception #"busy" (e/follow-up a (:session snap) {:prompt "again"}))))
          (let [w (run-worker ref)
                waited (e/wait a [(:run snap)] {:timeout-ms 20000})
                final (first (:runs waited))]
            (is (:condition-met waited))
            (is (= :committed (:status @w)))
            (is (= "succeeded" (:outcome final)))
            (is (= "echo: tell me something" (get-in final [:result :text])))
            (is (true? (:detached final)))
            (is (= [{:state "finished" :outcome "succeeded"}]
                   (map #(select-keys % [:state :outcome]) (e/runs a {:all-projects true}))))
            (is (:native-session-id (:result final)))
            (testing "a duplicate claim does nothing"
              (is (= :not-claimed (:status (worker/run! {:reopen (:store ref) :run (:run ref) :token (:token ref)}))))
              (is (= "succeeded" (:outcome (e/inspect a (:run snap))))))
            (testing "the session can be followed up afterwards, in a detached run or not"
              (let [n (e/follow-up a (:session snap) {:prompt "again"})]
                (is (re-find #"resumed" (get-in (first (:runs (e/wait a [(:run n)] {:timeout-ms 20000}))) [:result :text])))))))
        (finally (e/close! a) (store/close! s))))
    (println "skipping a-detached-run-is-launched-by-reference-and-run-by-the-worker: needs Babashka with pod-sqlite on the PATH")))

(deftest an-expired-launch-is-not-executed
  (if sqlite?
    (let [s (store/sqlite {:db (temp-db)})
          refs (atom [])
          a (detached-engine s #(swap! refs conj %) :launch-expiry-ms 1)]
      (try
        (let [snap (detached-run a "never runs")
              ref (first @refs)]
          (Thread/sleep 30)
          (is (= :not-claimed (:status (worker/run! {:reopen (:store ref) :run (:run ref) :token (:token ref)}))))
          (let [final (e/inspect a (:run snap))]
            (is (= "finished" (:state final)))
            (is (= "failed" (:outcome final)))
            (is (= :launch-expired (get-in final [:result :error :kind]))))
          (is (nil? (:holder (store/session s (:session snap)))))
          (testing "a starting run is failed on a read, once it expired"
            (let [snap2 (detached-run a "also never runs")]
              (Thread/sleep 30)
              (is (= "failed" (:outcome (first (:runs (e/wait a [(:run snap2)] {:timeout-ms 5000})))))))))
        (finally (e/close! a) (store/close! s))))
    (println "skipping an-expired-launch-is-not-executed: needs Babashka with pod-sqlite on the PATH")))

(deftest a-launcher-that-throws-fails-the-run
  (if sqlite?
    (let [s (store/sqlite {:db (temp-db)})
          a (detached-engine s (fn [_] (throw (ex-info "no runtime" {}))))]
      (try
        (let [snap (detached-run a "x")]
          (is (= "finished" (:state snap)))
          (is (= "failed" (:outcome snap)))
          (is (= :launch-failed (get-in snap [:result :error :kind])))
          (is (= "failed" (:outcome (e/inspect a (:run snap))))))
        (finally (e/close! a) (store/close! s))))
    (println "skipping a-launcher-that-throws-fails-the-run: needs Babashka with pod-sqlite on the PATH")))

(deftest the-launching-engines-close-leaves-a-detached-run-going
  (if sqlite?
    (let [db (temp-db)
          s (store/sqlite {:db db})
          s2 (store/sqlite {:db db})
          refs (atom [])
          a (detached-engine s #(swap! refs conj %))
          b (e/engine {:store s2 :execution-options {:binary fake}})]
      (try
        (let [snap (detached-run a "sleep 2")
              w (run-worker (first @refs))]
          (is (= "running" (:state (await-state b (:run snap) "running"))))
          (is (= {:cancelled 0 :unsettled [] :ledger []} (e/close! a)))
          (is (= "running" (:state (e/inspect b (:run snap)))))
          (let [final (first (:runs (e/wait b [(:run snap)] {:timeout-ms 20000})))]
            (is (= "succeeded" (:outcome final)))
            (is (= :committed (:status @w)))))
        (finally (e/close! b) (store/close! s) (store/close! s2))))
    (println "skipping the-launching-engines-close-leaves-a-detached-run-going: needs Babashka with pod-sqlite on the PATH")))

(deftest another-engine-cancels-a-detached-run
  (if sqlite?
    (let [db (temp-db)
          s (store/sqlite {:db db})
          s2 (store/sqlite {:db db})
          refs (atom [])
          a (detached-engine s #(swap! refs conj %))
          b (e/engine {:store s2 :execution-options {:binary fake}})]
      (try
        (let [snap (detached-run a "sleep 30")
              w (run-worker (first @refs))]
          (is (= "running" (:state (await-state b (:run snap) "running"))))
          (let [stopped (e/interrupt b (:run snap))]
            (is (= "cancelled" (:outcome stopped)))
            (is (= "confirmed" (:settlement stopped))))
          (is (= :committed (:status (deref w 20000 :timeout))))
          (is (= "cancelled" (:outcome (e/inspect a (:run snap))))))
        (finally (e/close! a) (e/close! b) (store/close! s) (store/close! s2))))
    (println "skipping another-engine-cancels-a-detached-run: needs Babashka with pod-sqlite on the PATH")))

(deftest detaching-needs-a-store-a-launcher-and-plain-data
  (let [launch (fn [_] nil)]
    (testing "no store"
      (let [g (e/engine {:execution-options {:binary fake} :launcher launch})]
        (is (thrown-with-msg? Exception #"store" (detached-run g "x")))))
    (testing "a store that cannot be reopened"
      (let [g (detached-engine (store/memory) launch)]
        (is (thrown-with-msg? Exception #"store" (detached-run g "x")))))
    (when sqlite?
      (let [s (store/sqlite {:db (temp-db)})]
        (try
          (testing "no launcher"
            (let [g (e/engine {:store s :execution-options {:binary fake}})]
              (is (thrown-with-msg? Exception #"launcher" (detached-run g "x")))))
          (testing "callbacks in the execution options"
            (let [g (detached-engine s launch :execution-options {:binary fake :on-event println})]
              (is (thrown-with-msg? Exception #"plain data" (detached-run g "x")))))
          (testing "nothing was recorded for a refused run"
            (is (empty? (store/runs s {}))))
          (finally (store/close! s)))))))

;; Two independent connections racing for one ticket

(defn- race
  "Run each of fs on its own thread, released together; their results."
  [fs]
  (let [go (promise)
        ps (mapv (fn [f] (future @go (f))) fs)]
    (deliver go true)
    (mapv #(deref % 30000 ::timeout) ps)))

(defn- start-ticket! [s owner rid token expires]
  (store/claim-session! s "session-1" owner (constantly false))
  (store/put-starting! s {:id rid :session "session-1" :provider :claude :owner owner
                          :started-at (str (java.time.Instant/now))}
                       {:token token :expires-at expires :spec {:version 1 :prompt "p"}}))

(deftest two-workers-claiming-one-ticket-have-exactly-one-winner
  (if sqlite?
    (let [db (temp-db)
          a (store/sqlite {:db db})
          b (store/sqlite {:db db})
          owner {:pid 1 :started "x" :instance "launcher"}]
      (try
        (store/put-session! a {:id "session-1" :config {:cwd cwd}})
        (dotimes [i 10]
          (let [rid (str "run-" i)
                soon (str (.plusSeconds (java.time.Instant/now) 60))]
            (start-ticket! a owner rid "tok" soon)
            (let [results (race [#(store/claim-launch! a rid "tok" {:pid 2 :instance "a"})
                                 #(store/claim-launch! b rid "tok" {:pid 3 :instance "b"})])]
              (is (= 1 (count (remove nil? results))) "exactly one claim wins")
              (is (= "running" (:state (store/run a rid))))
              (is (= (:instance (:owner (store/run a rid)))
                     (if (first results) "a" "b"))))
            (store/finish-run! a rid {:snapshot {:outcome "succeeded"}})))
        (finally (store/close! a) (store/close! b))))
    (println "skipping two-workers-claiming-one-ticket-have-exactly-one-winner: needs Babashka with pod-sqlite on the PATH")))

(deftest a-claim-racing-an-expiry-has-exactly-one-outcome
  (if sqlite?
    (let [db (temp-db)
          a (store/sqlite {:db db})
          b (store/sqlite {:db db})
          owner {:pid 1 :started "x" :instance "launcher"}]
      (try
        (store/put-session! a {:id "session-1" :config {:cwd cwd}})
        (dotimes [i 10]
          (let [rid (str "run-" i)
                expires (str (.plusMillis (java.time.Instant/now) 40))
                starting? #(= "starting" (:state (store/run a rid)))]
            (start-ticket! a owner rid "tok" expires)
            (let [[spec expired]
                  (race [#(loop [] (or (store/claim-launch! a rid "tok" {:pid 2 :instance "claimer"})
                                       (when (starting?) (recur))))
                         #(loop [] (or (store/expire-launch! b rid {:outcome "failed"})
                                       (when (starting?) (recur))))])
                  r (store/run a rid)]
              (is (not= ::timeout spec))
              (is (not= ::timeout expired))
              (is (not (and spec expired)) "never both")
              (is (or spec expired) "one of them")
              (if spec
                (is (= "running" (:state r)))
                (do (is (= "finished" (:state r)))
                    (is (= {:outcome "failed"} (:snapshot r)))))
              (is (nil? (store/claim-launch! b rid "tok" {:pid 3 :instance "late"}))))
            (when (= "running" (:state (store/run a rid)))
              (store/finish-run! a rid {:snapshot {:outcome "succeeded"}}))))
        (finally (store/close! a) (store/close! b))))
    (println "skipping a-claim-racing-an-expiry-has-exactly-one-outcome: needs Babashka with pod-sqlite on the PATH")))

(deftest a-cancellation-recorded-before-the-claim-wins-in-the-worker
  (if sqlite?
    (let [s (store/sqlite {:db (temp-db)})
          refs (atom [])
          a (detached-engine s #(swap! refs conj %))
          events (str (java.io.File/createTempFile "events" ".log"))]
      (try
        (.delete (io/file events))
        (let [snap (detached-run a (str "events " events))
              ref (first @refs)]
          (is (some? (store/request-cancel! s (:run snap) {:pid 1})))
          (is (= :not-claimed (:status (worker/run! {:reopen (:store ref) :run (:run ref) :token (:token ref)}))))
          (is (not (.exists (io/file events))) "no provider started")
          (is (= "cancelled" (:outcome (e/inspect a (:run snap)))))
          (is (nil? (:holder (store/session s (:session snap))))))
        (finally (e/close! a) (store/close! s))))
    (println "skipping a-cancellation-recorded-before-the-claim-wins-in-the-worker: needs Babashka with pod-sqlite on the PATH")))
