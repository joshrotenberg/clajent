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
    (#'receipts/write! out receipt)
    (.write out "a recipe's own diagnostic\n")
    (#'receipts/write! out receipt)
    (is (= 4 (count (str/split-lines (str out)))) "a newline inside a value stays on its line")
    (is (str/starts-with? (second (str/split-lines (str out))) "cj: receipt {"))
    (is (= [receipt receipt] (receipts/parse (str out))) "other stderr lines are not receipts")))

(defn- turn-with-receipts
  "Run one hooks/run! turn of provider in dir on the provider double with
  fixture, with receipts on for recipe \"r\" and written to out (a fresh
  StringWriter by default) and version as provider-version (version-double by
  default). Returns [result receipts]."
  [dir provider fixture & [{:keys [out attach-options version]}]]
  (.setExecutable (io/file fixture-binary) true)
  (spit (io/file dir "fixture.json") (json/write-str fixture))
  (let [out (or out (java.io.StringWriter.))
        [result] (with-redefs [receipts/provider-version (or version version-double)]
                   (receipts/with-receipts out
                     #(receipts/with-recipe "r"
                        (fn [] (hooks/run! {:provider provider :cwd (str dir) :prompt "the secret prompt" :model "m"}
                                           [] {:binary fixture-binary} (or attach-options {}))))))]
    [result (receipts/parse (str out))]))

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
  "cj! in dir with the user's config under dir/user, durable runs under
  dir/runs and every provider turn run on the provider double."
  [dir & args]
  (let [real clajent.core/start!]
    (.setExecutable (io/file fixture-binary) true)
    (with-redefs [skills/config-dir (constantly (io/file dir "user"))
                  config/user-file (constantly (io/file dir "user" "cj.edn"))
                  runs/root (constantly (str dir "/runs"))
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
