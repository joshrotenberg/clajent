(ns clajent.cli-receipts-test
  (:require [clajent.cli-support :refer [cj! issues-repo! recipe! run-id]]
            [clajent.cli.config :as config]
            [clajent.cli.hooks :as hooks]
            [clajent.cli.receipts :as receipts]
            [clajent.cli.runs :as runs]
            [clajent.cli.skills :as skills]
            [clajent.core]
            [clajent.git]
            [clajent.internal.liveness :as liveness]
            [clajent.python-fixtures :as python]
            [clajent.tools-test-support :refer [with-directory write!]]
            [clajent.worktree :as worktree]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private defined-provider-version
  "receipts/provider-version as defined, which the test runner replaces while
  the suites run."
  receipts/provider-version)

(def ^:private defined-settings
  "receipts/settings as defined, which the test runner replaces with the
  defaults while the suites run."
  receipts/settings)

(def ^:private fixture-binary (python/fixture "provider.py"))

(def ^:private version-double
  (fn [provider _] {:executable (str "/opt/" (name provider)) :version "9.9.9 (double)"}))

(deftest receipt-args
  (is (= [true ["17" "--durable"]] (receipts/receipt-args ["17" "--receipts" "--durable"])))
  (is (= [false ["17"]] (receipts/receipt-args ["17"]))))

(deftest source-revision
  (with-directory
    (fn [dir]
      (is (= {:revision :unknown} (receipts/source-revision nil)) "no source root")
      (is (= {:revision :non-git} (receipts/source-revision dir)))
      (let [repo (issues-repo! dir)
            head (str/trim (clajent.git/git repo "rev-parse" "HEAD"))]
        (is (= {:revision head :dirty? false} (receipts/source-revision repo)))
        (testing "a directory inside some other checkout is not a Git source"
          (.mkdirs (io/file repo "vendor" "cj"))
          (is (= {:revision :non-git} (receipts/source-revision (str repo "/vendor/cj")))))
        (write! repo "a.txt" "changed")
        (is (= {:revision head :dirty? true} (receipts/source-revision repo)))))))

(deftest probe-version
  (with-directory
    (fn [dir]
      (let [script (fn [name body] (doto (io/file (write! dir (str "bin/" name) (str "#!/bin/sh\n" body "\n")))
                                     (.setExecutable true)))
            probe #(receipts/probe-version (str (io/file dir "bin" %)) dir)
            version (comp :version probe)]
        (script "ok" "echo \"fake-cli 1.2.3 (double)\"; echo second line")
        (script "fails" "echo 9.9.9; exit 3")
        (script "silent" "true")
        (script "long" (str "printf '" (apply str (repeat 300 "v")) "\\n'"))
        (is (= {:executable (str dir "/bin/ok") :version "fake-cli 1.2.3 (double)"} (probe "ok")) "the first line")
        (is (= :unknown (version "fails")))
        (is (= :unknown (version "silent")))
        (is (= {:executable (str dir "/bin/missing") :version :unknown} (probe "missing"))
            "an executable that does not exist")
        (is (= 200 (count (version "long"))))
        (testing "provider-version probes a provider's CLI once per process"
          (let [probes (atom [])]
            (with-redefs [receipts/probe-version (fn [executable _] (swap! probes conj executable)
                                                   {:executable executable :version "v"})]
              (is (= {:executable "cj-receipts-test-cli" :version "v"}
                     (defined-provider-version :cj-receipts-test-cli dir)
                     (defined-provider-version :cj-receipts-test-cli dir)))
              (is (= ["cj-receipts-test-cli"] @probes)))))
        (testing "callers that ask at once wait for the one probe"
          (let [probes (atom 0)
                entered (promise)
                release (promise)]
            (with-redefs [receipts/probe-version (fn [executable _]
                                                   (swap! probes inc)
                                                   (deliver entered true)
                                                   (deref release 5000 nil)
                                                   {:executable executable :version "v"})]
              (let [callers (doall (repeatedly 4 #(future (defined-provider-version :cj-receipts-concurrent-cli dir))))]
                (deref entered 5000 nil)
                ;; Long enough for the other callers to reach the cache.
                (Thread/sleep 100)
                (deliver release true)
                (is (= (repeat 4 {:executable "cj-receipts-concurrent-cli" :version "v"})
                       (map #(deref % 5000 :timeout) callers)))
                (is (= 1 @probes))))))
        (testing "a probe that is interrupted keeps nothing, so the next caller probes again"
          (let [probes (atom 0)]
            (with-redefs [receipts/probe-version (fn [executable _]
                                                   (when (= 1 (swap! probes inc)) (throw (InterruptedException.)))
                                                   {:executable executable :version "v"})]
              (is (thrown? InterruptedException (defined-provider-version :cj-receipts-interrupted-cli dir)))
              (is (= {:executable "cj-receipts-interrupted-cli" :version "v"}
                     (defined-provider-version :cj-receipts-interrupted-cli dir)))
              (is (= 2 @probes)))))))))

(deftest a-receipt-is-one-prefixed-line
  (let [out (java.io.StringWriter.)
        receipt {:cj/receipt :status :note "two\nlines"}]
    (.write out "cj: durable run 20261030-abc\n")
    (#'receipts/write! {:out out} receipt)
    (.write out "a recipe's own diagnostic\n")
    (#'receipts/write! {:out out} receipt)
    (is (= 4 (count (str/split-lines (str out)))) "a newline inside a value stays on its line")
    (is (str/starts-with? (second (str/split-lines (str out))) "cj: receipt {"))
    (is (= [receipt receipt] (receipts/parse (str out))) "other stderr lines are not receipts")))

(defn- turn-with-receipts
  "Run one hooks/run! turn of provider in dir on the provider double with
  fixture, with receipts on for recipe \"r\", written to out (a fresh
  StringWriter unless opts has :out, which may be nil) and to files under
  root when given, and version as provider-version (version-double by
  default). Returns [result receipts], the receipts written to out."
  [dir provider fixture & [{:keys [attach-options version root] :as opts}]]
  (.setExecutable (io/file fixture-binary) true)
  (spit (io/file dir "fixture.json") (json/write-str fixture))
  (let [out (if (contains? opts :out) (:out opts) (java.io.StringWriter.))
        [result] (with-redefs [receipts/provider-version (or version version-double)]
                   (receipts/with-receipts {:out out :root root}
                     #(receipts/with-recipe "r"
                        (fn [] (hooks/run! {:provider provider :cwd (str dir) :prompt "the secret prompt" :model "m"}
                                           [] {:binary fixture-binary} (or attach-options {}))))))]
    [result (receipts/parse (str out))]))

(defn- file-receipts
  "The receipts in the receipt file f, one EDN map per line."
  [f]
  (mapv edn/read-string (str/split-lines (slurp f))))

(deftest receipts-root
  (is (= "/state/cj/receipts" (receipts/root {"XDG_STATE_HOME" "/state"} "/home/u")))
  (is (= "/home/u/.local/state/cj/receipts" (receipts/root {"XDG_STATE_HOME" "state"} "/home/u"))
      "a relative XDG_STATE_HOME is ignored")
  (is (= "/home/u/.local/state/cj/receipts" (receipts/root {} "/home/u"))))

(deftest options-come-from-the-flag-and-cj-edn
  (let [err (java.io.StringWriter.)
        options #(receipts/options %1 (config/receipt-settings %2) err "/r")]
    (is (nil? (options false {})) "off without --receipts or :file true")
    (is (nil? (options false {:receipts {:file false :stderr false :keep-days 3}})))
    (is (= {:out err :root "/r" :keep-days 7} (options true {})) "--receipts: stderr and the file")
    (is (= {:out err :root "/r" :keep-days 7} (options false {:receipts {:file true}}))
        ":file true turns them on without the flag")
    (is (= {:out nil :root "/r" :keep-days 7} (options true {:receipts {:stderr false}}))
        ":stderr false keeps only the file")
    (is (= {:out nil :root "/r" :keep-days 3} (options false {:receipts {:file true :stderr false :keep-days 3}})))))

(deftest settings-come-from-every-cj-edn-layer
  (with-directory
    (fn [dir]
      (with-redefs [skills/config-dir (constantly (io/file dir "user"))]
        (is (= config/default-receipts (defined-settings dir)) "no cj.edn")
        (write! dir "user/cj.edn" (pr-str {:receipts {:keep-days 3}}))
        (write! dir ".cj/cj.edn" (pr-str {:receipts {:file true}}))
        (is (= {:file true :stderr true :keep-days 3} (defined-settings dir))
            "a project's .cj/cj.edn merged over the user's")
        (write! dir ".cj/cj.edn" (pr-str {:receipts {:files true}}))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unknown keys :files" (defined-settings dir)))
        (testing "the test runner replaces it with the defaults, so a developer's cj.edn does not reach the suites"
          (is (= config/default-receipts (receipts/settings dir))))))))

(deftest with-receipts-takes-a-writer-as-before
  (let [out (java.io.StringWriter.)
        receipt {:cj/receipt :status :recipe "r" :owner {:pid 1 :started nil}}
        receipts (receipts/with-receipts out #(receipts/with-recipe "r" receipts/context))]
    (is (= {:out out :root nil :recipe "r"} (dissoc receipts :owner)) "the writer is :out, with no file")
    (#'receipts/write! receipts receipt)
    (is (= [receipt] (receipts/parse (str out))))))

(deftest run-key-names-a-runs-file
  (let [owner {:pid 4242 :started "2026-10-30T12:34:56.789Z"}]
    (is (= "work-issue-20261030-123456-3fa2c1"
           (receipts/run-key {:run "work-issue-20261030-123456-3fa2c1" :recipe "work-issue" :owner owner}))
        "a durable run's id")
    (is (= "ask-20261030-123456-4242" (receipts/run-key {:run nil :recipe "ask" :owner owner}))
        "else the recipe and the cj process")
    (is (= "a-b-unknown-4242" (receipts/run-key {:recipe "a/b" :owner {:pid 4242 :started nil}})))
    (is (= "-..-x" (receipts/run-key {:run "/../x"})) "no path separators")
    (is (= (io/file "/r" "ask-20261030-123456-4242.edn") (receipts/file "/r" {:recipe "ask" :owner owner})))))

(deftest a-runs-file-holds-its-stderr-receipts
  (with-directory
    (fn [dir]
      (let [root (str dir "/receipts")
            {:keys [pid]} (liveness/current)]
        (testing "with stderr and the file, the same receipts go to both"
          (let [[result rs] (turn-with-receipts dir :claude {"text" "the terminal answer"} {:root root})
                [name :as names] (vec (.list (io/file root)))
                text (slurp (io/file root name))]
            (is (= [:start :session :finish] (mapv :cj/receipt rs)))
            (is (= 1 (count names)))
            (is (re-matches (re-pattern (str "r-\\d{8}-\\d{6}-" pid "\\.edn")) name) "the recipe and the cj process")
            (is (= rs (file-receipts (io/file root name))) "one EDN line each, without the prefix")
            (is (not (str/includes? text receipts/prefix)))
            (is (not-any? #(str/includes? text %) ["secret prompt" "terminal answer" "Narration"])
                "no prompt or provider output, as on stderr")
            (is (= [{:state :finished :turns [{:turn-id (:run-id result) :state :finished :status :completed}]}]
                   (mapv #(-> (select-keys % [:state :turns])
                              (update :turns (partial mapv (fn [t] (select-keys t [:turn-id :state :status])))))
                         (receipts/scan root))))))
        (testing "without stderr the file still gets them, and the cj process's turns share it"
          (let [[result rs] (turn-with-receipts dir :codex {} {:out nil :root root})
                [name :as names] (vec (.list (io/file root)))
                in-file (file-receipts (io/file root name))]
            (is (= [] rs))
            (is (= 1 (count names)))
            (is (= [:start :session :finish] (mapv :cj/receipt (filter #(= (:run-id result) (:turn-id %)) in-file))))
            (is (= 6 (count in-file)))))))))

(defn- write-receipts!
  "Write receipts, one EDN map per line, as the receipt file root/NAME.edn,
  last written days days ago."
  [root name days & receipts]
  (let [f (io/file root (str name ".edn"))]
    (io/make-parents f)
    (spit f (str/join (map #(str (if (string? %) % (pr-str %)) "\n") receipts)))
    (.setLastModified f (- (System/currentTimeMillis) (long (* days 86400000))))
    f))

(defn- receipt [turn kind owner & [facts]]
  (merge {:cj/receipt kind :at "2026-10-30T00:00:00Z" :recipe "r" :run nil :turn-id turn :owner owner} facts))

(def ^:private dead-owner
  "This process's pid with a start it did not have: a process that is gone."
  {:pid (:pid (liveness/current)) :started "2000-01-01T00:00:00Z"})

(deftest scan-reads-each-turns-latest-state
  (with-directory
    (fn [dir]
      (let [root (str dir "/receipts")
            live (liveness/current)]
        (is (= [] (receipts/scan root)) "no root, no files")
        (write-receipts! root "r-1" 0
                         (receipt "t1" :start live {:cwd "/w" :provider :claude :model nil :at "2026-10-29T23:00:00Z"})
                         (receipt "t1" :session live {:session {:provider :claude :id "s1"}})
                         (receipt "t2" :start live {:cwd "/w" :provider :codex :model "m"})
                         (receipt "t1" :status live {:elapsed-ms 60000 :events 5 :last-event :tool})
                         (receipt "t2" :finish live {:status :completed :session nil :duration-ms 10})
                         "{:cj/receipt :status :turn-id"
                         "[:not :a :receipt]")
        (write-receipts! root "r-2" 1
                         (receipt "t3" :start dead-owner {:cwd "/w"})
                         (receipt "t3" :session dead-owner {:session {:provider :claude :id "s3"}}))
        (write-receipts! root "r-3" 2
                         (receipt "t4" :start dead-owner)
                         (receipt "t4" :finish dead-owner {:status :failed :error {:kind :exception}}))
        (write-receipts! root "empty" 3 "")
        (.mkdirs (io/file root "not-a-file.edn"))
        (spit (io/file root "notes.txt") "not receipts")
        (let [[one two three :as files] (receipts/scan root)]
          (is (= ["r-1" "r-2" "r-3"] (mapv :key files)) "last written first, files without receipts left out")
          (is (= (.getPath (io/file root "r-1.edn")) (:path one)))
          (is (= [:running :abandoned :finished] (mapv :state files)))
          (is (= [["t1" :running] ["t2" :finished]] (mapv (juxt :turn-id :state) (:turns one)))
              "each turn, in the order they started")
          (is (= {:cj/receipt :status :cwd "/w" :provider :claude :model nil :session {:provider :claude :id "s1"}
                  :elapsed-ms 60000 :events 5 :last-event :tool :owner live
                  :at "2026-10-30T00:00:00Z" :started-at "2026-10-29T23:00:00Z"}
                 (select-keys (first (:turns one)) [:cj/receipt :cwd :provider :model :session :elapsed-ms :events
                                                    :last-event :owner :at :started-at]))
              "its receipts merged: the start's facts and time, the latest session and status")
          (is (= [["t3" :abandoned {:provider :claude :id "s3"}]] (mapv (juxt :turn-id :state :session) (:turns two)))
              "a turn without :finish whose owner is gone is abandoned")
          (is (= [["t4" :finished :failed {:kind :exception}]] (mapv (juxt :turn-id :state :status :error) (:turns three)))
              "a turn whose last receipt is :finish is finished, failed or not"))))))

(deftest old-receipt-files-are-removed-when-a-run-starts
  (with-directory
    (fn [dir]
      (let [root (str dir "/receipts")
            listing #(set (.list (io/file root)))
            live (liveness/current)]
        (write-receipts! root "finished-old" 8 (receipt "t1" :start dead-owner) (receipt "t1" :finish dead-owner))
        (write-receipts! root "abandoned-old" 8 (receipt "t2" :start dead-owner))
        (write-receipts! root "running-old" 8 (receipt "t3" :start live))
        (write-receipts! root "unreadable-old" 8 "not a receipt")
        (write-receipts! root "finished-new" 6 (receipt "t4" :start dead-owner) (receipt "t4" :finish dead-owner))
        (write-receipts! root "abandoned-new" 6 (receipt "t5" :start dead-owner))
        (spit (io/file root "notes.txt") "not receipts")
        (.setLastModified (io/file root "notes.txt") 0)
        (receipts/with-receipts {:root root}
          #(is (= #{"running-old.edn" "finished-new.edn" "abandoned-new.edn" "notes.txt"} (listing))
                 "before the run: files older than 7 days, unless a turn in one is running"))
        (is (= #{(str root "/finished-new.edn") (str root "/abandoned-new.edn")} (set (receipts/prune! root 5)))
            "keep-days 5 removes the 6-day-old ones and returns their paths")
        (is (= #{"running-old.edn" "notes.txt"} (listing)))
        (receipts/with-receipts {:root root :keep-days 30} #(is (= #{"running-old.edn" "notes.txt"} (listing))))
        (is (= [] (receipts/prune! (str dir "/missing") 7)) "a root that does not exist")))))

(deftest hooks-run-writes-a-turns-receipts
  (with-directory
    (fn [dir]
      (doseq [[provider id] [[:claude "synthetic-session"] [:codex "c5bcce9c-3562-4d6f-b665-447d9b410333"]]]
        (testing (name provider)
          (let [[result [start session finish :as rs]]
                (turn-with-receipts dir provider {"text" "the terminal answer"} {:attach-options {:receipt {:tier :fast}}})
                [plain] (hooks/run! {:provider provider :cwd dir :prompt "the secret prompt" :model "m"}
                                    [] {:binary fixture-binary})]
            (is (= [:start :session :finish] (mapv :cj/receipt rs)))
            (is (every? #(= {:recipe "r" :run nil :turn-id (:run-id result) :owner (liveness/current)}
                            (select-keys % [:recipe :run :turn-id :owner]))
                        rs)
                "the core run id and the cj process, on every receipt")
            (is (= {:cwd dir :provider provider :model "m" :tier :fast
                    :envelope {:cj (receipts/cj-source) :providers {provider (version-double provider nil)}}}
                   (select-keys start [:cwd :provider :model :tier :envelope])))
            (is (= {:provider provider :id id} (:session session)))
            (is (= {:status :completed :session {:provider provider :id id} :duration-ms (:duration-ms result)}
                   (select-keys finish [:status :session :error :duration-ms])))
            (is (= (select-keys plain [:status :session :text]) (select-keys result [:status :session :text]))
                "the same result as without receipts")
            (is (not-any? #(str/includes? (pr-str rs) %) ["secret prompt" "terminal answer" "Narration"])
                "no prompt or provider output")))))))

(deftest a-receipt-that-cannot-be-written-is-dropped
  (with-directory
    (fn [dir]
      (testing "a closed stderr fails neither the start nor the finish of the turn"
        (let [closed (doto (java.io.BufferedWriter. (java.io.StringWriter.)) .close)
              [result rs] (turn-with-receipts dir :claude {"text" "done"} {:out closed})]
          (is (= :completed (:status result)))
          (is (= [] rs))))
      (testing "a write that lands with a flush that throws writes :finish once and returns the result"
        (let [lines (atom [])
              flaky (proxy [java.io.Writer] []
                      (write ([s] (swap! lines conj (str s))) ([_ _ _]))
                      (flush [] (throw (java.io.IOException. "stderr is gone")))
                      (close []))
              [result] (turn-with-receipts dir :claude {"text" "done"} {:out flaky})
              rs (receipts/parse (str/join @lines))]
          (is (= :completed (:status result)))
          (is (= [:start :session :finish] (mapv :cj/receipt rs))))))))

(defn- touch-when-ready
  "A future that creates dir/release once dir/ready exists and ms more have
  passed, which lets a gated provider double finish."
  [dir ms]
  (future (loop [n 0]
            (when (and (< n 1000) (not (.exists (io/file dir "ready"))))
              (Thread/sleep 10)
              (recur (inc n))))
          (Thread/sleep ms)
          (spit (io/file dir "release") "")))

(deftest receipts-report-status-while-a-turn-runs
  (with-directory
    (fn [dir]
      (let [release (touch-when-ready dir 300)
            [result rs] (with-redefs [receipts/status-interval-ms 50 receipts/poll-ms 10]
                          (turn-with-receipts dir :claude {"mode" "gated"}))
            statuses (filter #(= :status (:cj/receipt %)) rs)]
        @release
        (is (= :completed (:status result)))
        (is (= [:start :session] (mapv :cj/receipt (take 2 rs))))
        (is (= :finish (:cj/receipt (peek rs))) "and nothing after it")
        (is (<= 2 (count statuses)))
        (is (every? #(nat-int? (:events %)) statuses))
        (is (pos-int? (:events (last statuses))) "the provider events observed by then")
        (is (apply < (map :elapsed-ms statuses)))
        (is (every? #(<= 50 (:elapsed-ms %)) statuses) "the first one after an interval")))))

(deftest an-interrupted-wait-cancels-the-turn
  (with-directory
    (fn [dir]
      (let [handle (promise)
            done (promise)
            out (java.io.StringWriter.)
            real clajent.core/start!
            worker (with-redefs [clajent.core/start! (fn [& args] (let [h (apply real args)] (deliver handle h) h))
                                 receipts/poll-ms 10]
                     (let [w (future (try (turn-with-receipts dir :claude {"mode" "gated"} {:out out})
                                          (catch Throwable t t)
                                          (finally (deliver done true))))]
                       (loop [n 0]
                         (when (and (< n 1000) (not (.exists (io/file dir "ready"))))
                           (Thread/sleep 10)
                           (recur (inc n))))
                       (future-cancel w)
                       (deref done 20000 :timeout)
                       w))
            rs (receipts/parse (str out))
            turn (deref handle 0 nil)]
        (is (future-cancelled? worker))
        (is (= :cancelled (get-in (clajent.core/snapshot turn) [:process :stop-reason])) "the provider was cancelled")
        (is (not= ::pending (deref turn 0 ::pending)) "and has stopped")
        (is (false? (get-in (clajent.core/snapshot turn) [:process :alive?])))
        (is (= [:start :session :finish] (mapv :cj/receipt rs)))
        (is (= {:status :failed :session {:provider :claude :id "synthetic-session"} :error {:kind :exception}}
               (select-keys (peek rs) [:status :session :error])))))))

(defn- wait-until
  "True once (pred) is, checked every 10 ms for up to 5 s; false if it never is."
  [pred]
  (loop [n 0]
    (cond (pred) true
          (< n 500) (do (Thread/sleep 10) (recur (inc n)))
          :else false)))

(deftest an-interrupt-while-probing-starts-no-turn
  (with-directory
    (fn [dir]
      (let [probing (io/file dir "probing")
            slow (doto (io/file (write! dir "bin/slow" (str "#!/bin/sh\necho $$ > '" probing "'\nexec sleep 30\n")))
                   (.setExecutable true))
            starts (atom 0)
            thrown (promise)
            out (java.io.StringWriter.)
            real clajent.core/start!]
        ;; A deadline the test outlasts, so only a cancel stops the probe in time.
        (with-redefs [clajent.core/start! (fn [& args] (swap! starts inc) (apply real args))
                      receipts/version-timeout-ms 60000]
          (let [worker (future (deliver thrown (try (turn-with-receipts dir :claude {"text" "done"}
                                                                        {:out out :version (fn [_ cwd] (receipts/probe-version (str slow) cwd))})
                                                    (catch Throwable t t))))]
            (is (wait-until #(str/ends-with? (if (.exists probing) (slurp probing) "") "\n")) "the probe is running")
            (future-cancel worker)
            (deref thrown 20000 nil)))
        (let [pid (parse-long (str/trim (slurp probing)))]
          (is (instance? InterruptedException (deref thrown 0 nil)) "the interrupt reaches the caller")
          (is (zero? @starts) "no provider turn starts")
          (is (= [] (receipts/parse (str out))) "and no receipt is written")
          (is (wait-until #(not (liveness/alive? pid nil))) "the probe is cancelled, not left to its deadline"))))))

(deftest receipts-owner-is-the-worktree-claim-owner
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            claim (:owner (worktree/claim! repo repo {:what "receipts test"}))]
        (try
          (let [[_ rs] (turn-with-receipts repo :codex {})]
            (is (= (select-keys claim [:pid :started]) (:owner (first rs))))
            (is (apply = (map :owner rs)))
            (is (true? (:live? claim)))
            (is (liveness/alive? (get-in (first rs) [:owner :pid]) (get-in (first rs) [:owner :started]))))
          (finally (worktree/release! repo repo)))))))

(def turn-recipe
  (str "(ns t.receipts-turn \"Run one turn.\"\n"
       "  (:require [clajent.cli.turn :as turn] [clajent.git :as git]))\n"
       "(defn -main [& _]\n"
       "  (let [cwd (System/getProperty \"user.dir\")]\n"
       "    (select-keys (turn/run-turn! cwd {:prompt \"p\"}\n"
       "                                 {:base (git/resolve-commit cwd \"HEAD\") :fragment {:provider :claude}\n"
       "                                  :tier :default :no-gate true :user-settings false})\n"
       "                 [:status :session :attempts :envelope])))\n"))

(defn- read-all
  "Every EDN form in s."
  [s]
  (let [r (java.io.PushbackReader. (java.io.StringReader. s))]
    (vec (take-while #(not= ::eof %) (repeatedly #(edn/read {:eof ::eof} r))))))

(defn- cj-with-double
  "cj! in dir with the user's config under dir/user, receipt settings read
  from cj.edn as cj run reads them (the test runner uses the defaults),
  durable runs under dir/runs, receipt files under dir/receipts and every
  provider turn run on the provider double."
  [dir & args]
  (let [real clajent.core/start!]
    (.setExecutable (io/file fixture-binary) true)
    (with-redefs [skills/config-dir (constantly (io/file dir "user"))
                  config/user-file (constantly (io/file dir "user" "cj.edn"))
                  runs/root (constantly (str dir "/runs"))
                  receipts/settings defined-settings
                  receipts/default-root (constantly (str dir "/receipts"))
                  receipts/provider-version version-double
                  clajent.core/start! (fn [request & [options]] (real request (assoc options :binary fixture-binary)))]
      (apply cj! args))))

(deftest cj-run-receipts-go-to-stderr
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            session {:provider :claude :id "synthetic-session"}
            envelope {:cj (receipts/cj-source) :providers {:claude (version-double :claude nil)}}
            result-of (fn [out]
                        (let [[result :as all] (read-all out)]
                          (is (= 1 (count all)) "stdout is one EDN result")
                          result))]
        (spit (io/file repo "fixture.json") "{}")
        (recipe! (str repo "/.cj") "turned" turn-recipe)
        (testing "without --receipts stderr stays empty, and the result has its envelope"
          (let [{:keys [out err status]} (cj-with-double dir repo "run" "turned")
                result (result-of out)]
            (is (= 0 status))
            (is (= {:status :completed :session session :envelope envelope} (dissoc result :attempts)))
            (is (= [{:tier :default :provider :claude :model nil :status :completed :session session}]
                   (mapv #(dissoc % :turn-id) (:attempts result))))
            (is (= "" err))))
        (testing "--receipts writes the turn's receipts on stderr and leaves stdout one EDN result"
          (let [{:keys [out err status]} (cj-with-double dir repo "run" "turned" "--receipts")
                result (result-of out)
                rs (receipts/parse err)]
            (is (= 0 status))
            (is (= {:status :completed :session session :envelope envelope} (dissoc result :attempts)))
            (is (= [:start :session :finish] (mapv :cj/receipt rs)))
            (is (every? #(str/starts-with? % receipts/prefix) (str/split-lines err)))
            (is (every? #(= {:recipe "turned" :run nil :turn-id (get-in result [:attempts 0 :turn-id])}
                            (select-keys % [:recipe :run :turn-id]))
                        rs)
                "the turn's id is its attempt's :turn-id")
            (is (= {:cwd repo :tier :default :provider :claude :model nil :envelope envelope}
                   (select-keys (first rs) [:cwd :tier :provider :model :envelope])))
            (is (= session (:session (second rs)) (:session (peek rs))))))
        (testing "a durable run's receipts carry its id, read out of stderr beside the line that names it"
          (let [{:keys [out err]} (cj-with-double dir repo "run" "turned" "--durable" "--receipts")
                id (run-id err)
                result (result-of out)
                rs (receipts/parse err)]
            (is (some? id))
            (is (= :completed (:status result)))
            (is (= [:start :session :finish] (mapv :cj/receipt rs)))
            (is (every? #(= {:recipe "turned" :run id} (select-keys % [:recipe :run])) rs))
            (testing "and cj resume takes --receipts"
              (let [{:keys [out err status]} (cj-with-double dir repo "resume" id "--receipts")]
                (is (= 0 status))
                (is (= result (result-of out)) "a completed run prints its stored result")
                (is (str/includes? err "already completed"))
                (is (= [] (receipts/parse err)) "and runs no turn")))))))))

(deftest cj-run-ask-writes-receipts
  (testing "a recipe that calls clajent.cli.hooks/run! itself writes receipts too"
    (with-directory
      (fn [dir]
        (let [repo (issues-repo! dir)
              _ (spit (io/file repo "fixture.json")
                      (json/write-str {"data" {"answer" "a" "sources" [] "confidence" "high"}}))
              {:keys [out err status]} (cj-with-double dir repo "run" "ask" "where" "is" "it" "--provider" "claude" "--receipts")
              result (edn/read-string out)
              rs (receipts/parse err)]
          (is (= 0 status))
          (is (= :completed (:status result)))
          (is (= [:start :session :finish] (mapv :cj/receipt rs)))
          (is (every? #(= "ask" (:recipe %)) rs))
          (is (= {:cwd repo :provider :claude} (select-keys (first rs) [:cwd :provider])))
          (is (= {:status :completed :session {:provider :claude :id "synthetic-session"}}
                 (select-keys (peek rs) [:status :session]))))))))

(deftest cj-run-receipts-go-to-a-file
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            root (io/file dir "receipts")
            names #(vec (sort (.list root)))
            clear! #(run! (fn [^java.io.File f] (.delete f)) (.listFiles root))
            {:keys [pid]} (liveness/current)]
        (spit (io/file repo "fixture.json") "{}")
        (recipe! (str repo "/.cj") "turned" turn-recipe)
        (testing "without --receipts or :receipts in cj.edn no file is written"
          (is (= 0 (:status (cj-with-double dir repo "run" "turned"))))
          (is (not (.exists root))))
        (testing "--receipts writes them on stderr and to the cj process's file for a plain run"
          (let [{:keys [err status]} (cj-with-double dir repo "run" "turned" "--receipts")
                [name :as all] (names)]
            (is (= 0 status))
            (is (= 1 (count all)))
            (is (re-matches (re-pattern (str "turned-\\d{8}-\\d{6}-" pid "\\.edn")) name))
            (is (= [:start :session :finish] (mapv :cj/receipt (receipts/parse err))))
            (is (= (receipts/parse err) (file-receipts (io/file root name))) "the same receipts as stderr")
            (clear!)))
        (testing "a durable run's file is named by its id"
          (let [{:keys [err]} (cj-with-double dir repo "run" "turned" "--durable" "--receipts")
                id (run-id err)
                in-file (file-receipts (io/file root (str id ".edn")))]
            (is (= [(str id ".edn")] (names)))
            (is (= (receipts/parse err) in-file))
            (is (every? #(= id (:run %)) in-file))
            (clear!)))
        (testing "a project's .cj/cj.edn sets :receipts too"
          (let [project (write! repo ".cj/cj.edn" (pr-str {:receipts {:file true :stderr false}}))
                {:keys [err status]} (cj-with-double dir repo "run" "turned")
                [name :as all] (names)]
            (is (= 0 status))
            (is (= "" err))
            (is (= 1 (count all)))
            (is (= [:start :session :finish] (mapv :cj/receipt (file-receipts (io/file root name)))))
            (io/delete-file project)
            (clear!)))
        (testing ":receipts {:file true} in cj.edn turns them on without the flag"
          (write! dir "user/cj.edn" (pr-str {:receipts {:file true}}))
          (let [{:keys [err status]} (cj-with-double dir repo "run" "turned")
                [name] (names)]
            (is (= 0 status))
            (is (= [:start :session :finish] (mapv :cj/receipt (file-receipts (io/file root name)))))
            (is (= (receipts/parse err) (file-receipts (io/file root name))))
            (clear!)))
        (testing ":receipts {:stderr false} keeps them in the file only, with --receipts too"
          (write! dir "user/cj.edn" (pr-str {:receipts {:file true :stderr false}}))
          (doseq [args [["run" "turned"] ["run" "turned" "--receipts"]]]
            (let [{:keys [err status]} (apply cj-with-double dir repo args)
                  [name :as all] (names)]
              (is (= 0 status))
              (is (= "" err))
              (is (= 1 (count all)))
              (is (= [:start :session :finish] (mapv :cj/receipt (file-receipts (io/file root name)))))
              (clear!))))
        (testing "a :receipts cj.edn cannot use fails the run before it starts"
          (write! dir "user/cj.edn" (pr-str {:receipts {:keep-days 0}}))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #":receipts :keep-days"
                                (cj-with-double dir repo "run" "turned" "--receipts")))
          (is (= [] (names))))))))
