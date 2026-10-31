(ns clajent.durable-test
  (:require [clajent.durable :as durable]
            [clajent.internal.data :as data]
            [clajent.process-test :as fixture]
            [clajent.task :as task]
            [clajent.tools-test-support :refer [with-directory error-data]]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]))

(defn- wait-for [f]
  (let [deadline (+ (System/nanoTime) 60000000000)]
    (loop []
      (or (f) (if (< (System/nanoTime) deadline)
                (do (Thread/sleep 20) (recur))
                (throw (ex-info "Observation did not arrive" {})))))))

(defn- write-journal!
  "Write records as an earlier, dead attempt would have left them."
  [root id records]
  (let [file (io/file root id "journal.edn")]
    (io/make-parents file)
    (doseq [record records]
      (spit file (str (pr-str (assoc record :at "2026-10-29T00:00:00Z")) "\n") :append true))))

(defn- dead-attempt [n & steps]
  ;; This process's pid without an active run in it reads as a dead owner.
  (into [{:type :durable/attempt :id "job" :name "job" :attempt n
          :pid (.pid (java.lang.ProcessHandle/current)) :run-id (str "run-" n)}]
        (map (fn [path] {:type :step/started :path path :attempt n}) steps)))

(deftest completed-steps-are-not-run-again
  (with-directory
    (fn [root]
      (let [calls (atom [])
            fail? (atom true)
            body (fn [ctx]
                   (let [plan (task/run! ctx {:key :plan} (fn [_] (swap! calls conj :plan) {:steps 2}))
                         items (task/map! ctx {:concurrency 2}
                                          (fn [ctx n] (task/run! ctx {:key [:item n]}
                                                                 (fn [_] (swap! calls conj [:item n]) (* n 10))))
                                          [1 2])]
                     (task/run! ctx {:key :finish}
                                (fn [_]
                                  (swap! calls conj :finish)
                                  (when @fail? (throw (ex-info "finish failed" {:kind :test})))
                                  {:plan plan :items items}))))
            options {:name "memo" :id "memo-1" :root root}
            first-result (durable/run! options body)]
        (is (= :failed (:status first-result)))
        (is (= :test (get-in first-result [:error :data :kind])))
        (is (= :failed (get-in first-result [:steps [:finish] :status])))
        (is (= #{:plan [:item 1] [:item 2] :finish} (set @calls)))
        (reset! calls [])
        (reset! fail? false)
        (let [result (durable/run! options body)]
          (is (= :completed (:status result)))
          (is (= {:plan {:steps 2} :items [10 20]} (:value result)))
          (is (= [:finish] @calls))
          (is (= 2 (:attempts result)))
          (is (= :completed (get-in result [:run :status])))
          (is (data/edn-data? result)))
        (reset! calls [])
        (is (= :completed (:status (durable/run! options body))))
        (is (= [] @calls))
        (is (= #{:durable/attempt :durable/finished :step/started :step/completed :step/failed}
               (set (map :type (durable/journal options)))))))))

(deftest a-key-may-not-repeat-within-one-run
  (with-directory
    (fn [root]
      (let [result (durable/run! {:name "dup" :id "dup" :root root}
                                 (fn [ctx]
                                   (task/run! ctx {:key :a} (fn [_] 1))
                                   (task/run! ctx {:key :a} (fn [_] 2))))]
        (is (= :failed (:status result)))
        (is (= :durable-duplicate-key (get-in result [:error :data :kind])))))))

(deftest options-are-validated
  (with-directory
    (fn [root]
      (is (= :invalid-input (:kind (error-data #(durable/run! {:name "x" :id "../x" :root root} identity)))))
      (is (= :invalid-input (:kind (error-data #(durable/run! {:name "x" :id "x" :root "relative"} identity)))))
      (is (= :invalid-input (:kind (error-data #(durable/run! {:name "x" :id "x" :root root :on-interrupt :maybe} identity)))))
      (is (= :invalid-input (:kind (error-data #(durable/gate! {} {:key :g :message "m" :choices ["a"]})))))
      (is (nil? (durable/status {:root root :id "absent"}))))))

(deftest interrupted-steps-respect-the-restart-limit
  (with-directory
    (fn [root]
      (write-journal! root "job" (concat (dead-attempt 1 [:work]) (dead-attempt 2 [:work])))
      (let [status (durable/status {:root root :id "job"})]
        (is (= :interrupted (:status status)))
        (is (= {:path [:work] :starts 2 :interrupted 2 :status :interrupted}
               (get-in status [:steps [:work]]))))
      (let [calls (atom 0)
            body (fn [ctx] (task/run! ctx {:key :work} (fn [_] (swap! calls inc) :done)))
            limited (durable/run! {:name "job" :id "job" :root root :restart-limit 1} body)]
        (is (= :failed (:status limited)))
        (is (= {:kind :durable-restart-limit :path [:work] :interrupted 2 :failures 0 :restart-limit 1}
               (get-in limited [:error :data])))
        (is (zero? @calls))
        (testing "a per-step limit overrides the run default"
          (let [result (durable/run! {:name "job" :id "job" :root root :restart-limit 1}
                                     (fn [ctx] (task/run! ctx {:key :work :restart-limit 2}
                                                          (fn [_] (swap! calls inc) :done))))]
            (is (= :completed (:status result)))
            (is (= 1 @calls))))))))

(deftest default-restart-limit-allows-three-restarts
  (with-directory
    (fn [root]
      (write-journal! root "job" (mapcat #(dead-attempt % [:work]) [1 2 3]))
      (is (= 3 durable/default-restart-limit))
      (is (= :completed (:status (durable/run! {:name "job" :id "job" :root root}
                                               (fn [ctx] (task/run! ctx {:key :work} (fn [_] :ok)))))))))
  (with-directory
    (fn [root]
      (write-journal! root "job" (mapcat #(dead-attempt % [:work]) [1 2 3 4]))
      (is (= :durable-restart-limit
             (get-in (durable/run! {:name "job" :id "job" :root root}
                                   (fn [ctx] (task/run! ctx {:key :work} (fn [_] :ok))))
                     [:error :data :kind]))))))

(deftest plain-step-fail-policy-stops-until-changed
  (with-directory
    (fn [root]
      (write-journal! root "job" (dead-attempt 1 [:work]))
      (let [body (fn [ctx] (task/run! ctx {:key :work} (fn [_] :ok)))
            options {:name "job" :id "job" :root root :on-interrupt :fail}]
        (is (= :durable-interrupted (get-in (durable/run! options body) [:error :data :kind])))
        (is (= :durable-interrupted (get-in (durable/run! options body) [:error :data :kind])))
        (is (= :completed (:status (durable/run! (assoc options :on-interrupt :retry) body))))))))

(deftest gates-survive-a-restart
  (with-directory
    (fn [root]
      (let [builds (atom 0)
            options {:name "merge" :id "pr-42" :root root}
            body (fn [ctx]
                   (let [build (task/run! ctx {:key :build} (fn [_] (swap! builds inc) {:ok true}))
                         choice (durable/gate! ctx {:key :approve-merge :message "Approve merge?"
                                                    :choices ["merge" "close"] :data build})]
                     {:choice choice}))
            waiting (durable/run! options body)]
        (is (= :waiting (:status waiting)))
        (is (= [:approve-merge] (:gate waiting)))
        (is (= {:path [:approve-merge] :message "Approve merge?" :choices ["merge" "close"]
                :data {:ok true} :status :pending}
               (get-in waiting [:gates [:approve-merge]])))
        (is (= :waiting (:status (durable/status options))))
        (is (= :invalid-input (:kind (error-data #(durable/respond! options [:approve-merge] "maybe")))))
        (is (nil? (durable/respond! options [:unknown] "merge")))
        (is (true? (durable/respond! options [:approve-merge] "merge")))
        (is (nil? (durable/respond! options [:approve-merge] "close")))
        (let [result (durable/run! options body)]
          (is (= :completed (:status result)))
          (is (= {:choice "merge"} (:value result)))
          (is (= 1 @builds))
          (is (= :answered (get-in result [:gates [:approve-merge] :status]))))))))

(deftest a-gate-can-wait-for-a-live-answer
  (with-directory
    (fn [root]
      (let [options {:name "live" :id "live" :root root}
            result (future (durable/run! options
                                         #(durable/gate! % {:key :go :message "Go?" :choices ["yes" "no"]
                                                            :wait-ms Long/MAX_VALUE})))]
        (wait-for #(= :pending (get-in (durable/status options) [:gates [:go] :status])))
        (is (= :running (:status (durable/status options))))
        (is (= :durable-running
               (:kind (error-data #(durable/run! options (fn [_] :second))))))
        (is (true? (durable/respond! options [:go] "no")))
        (is (= "no" (:value (deref result 10000 ::timeout))))))))

(deftest runs-lists-journals-and-tolerates-a-torn-tail
  (with-directory
    (fn [root]
      (durable/run! {:name "a" :id "a" :root root} (fn [ctx] (task/run! ctx {:key :s} (fn [_] 1))))
      (durable/run! {:name "b" :id "b" :root root} (fn [_] (throw (ex-info "no" {}))))
      (.mkdirs (io/file root "not-a-run"))
      (is (= [["a" :completed] ["b" :failed]] (mapv (juxt :id :status) (durable/runs root))))
      (spit (io/file root "a" "journal.edn") "{:type :step/comp" :append true)
      (is (= 1 (:skipped-lines (durable/status {:root root :id "a"}))))
      (is (= :completed (:status (durable/run! {:name "a" :id "a" :root root}
                                               (fn [ctx] (task/run! ctx {:key :s} (fn [_] 2)))))))
      (is (= 1 (:skipped-lines (durable/status {:root root :id "a"})))))))

(deftest agent-steps-record-their-session
  (fixture/with-fixture [cwd {"text" "provider answer"}]
    (with-directory
      (fn [root]
        (let [result (durable/run! {:name "agent" :id "agent" :root root}
                                   #(task/agent! % {:key :implement} (fixture/request :claude cwd)
                                                 {:binary fixture/fixture-binary}))]
          (is (= :completed (:status result)))
          (is (= "provider answer" (get-in result [:value :text])))
          (is (= {:provider :claude :id "synthetic-session"}
                 (get-in result [:steps [:implement] :session]))))))))

(deftest a-rerun-parent-serves-its-completed-child-from-the-journal
  (with-directory
    (fn [root]
      (let [calls (atom [])
            fail? (atom true)
            body (fn [ctx]
                   (task/run! ctx {:key :outer}
                              (fn [child]
                                (swap! calls conj :outer)
                                (let [inner (task/run! child {:key :inner}
                                                       (fn [_] (swap! calls conj :inner) 7))]
                                  (when @fail? (throw (ex-info "outer failed" {:kind :test})))
                                  (inc inner)))))
            options {:name "nested" :id "nested" :root root}]
        (is (= :failed (:status (durable/run! options body))))
        (reset! fail? false)
        (let [result (durable/run! options body)]
          (is (= :completed (:status result)))
          (is (= 8 (:value result)))
          (is (= [:outer :inner :outer] @calls))
          (is (= :completed (get-in result [:steps [:outer :inner] :status]))))))))

(deftest a-gate-inside-a-step-suspends-and-completes-on-the-rerun
  (with-directory
    (fn [root]
      (let [options {:name "inner-gate" :id "inner-gate" :root root}
            body (fn [ctx]
                   (task/run! ctx {:key :review}
                              (fn [child]
                                {:choice (durable/gate! child {:key :approve :message "Approve?"
                                                               :choices ["yes" "no"]})})))
            waiting (durable/run! options body)]
        (is (= :waiting (:status waiting)))
        (is (= [:review :approve] (:gate waiting)))
        (is (= :waiting (get-in waiting [:steps [:review] :status])))
        (is (true? (durable/respond! options [:review :approve] "yes")))
        (let [result (durable/run! options body)]
          (is (= :completed (:status result)))
          (is (= {:choice "yes"} (:value result)))
          (is (= :completed (get-in result [:steps [:review] :status])))
          (is (= 2 (get-in result [:steps [:review] :starts]))))))))

(deftest process-steps-are-memoized
  (with-directory
    (fn [root]
      (let [log (io/file root "process-runs")
            fail? (atom true)
            body (fn [ctx]
                   (let [result (task/process! ctx {:key :check}
                                               {:argv ["sh" "-c" (str "echo run >> " (pr-str (str log)))]
                                                :cwd root})]
                     (task/run! ctx {:key :after}
                                (fn [_]
                                  (when @fail? (throw (ex-info "after failed" {:kind :test})))
                                  (:status result)))))
            options {:name "proc" :id "proc" :root root}]
        (is (= :failed (:status (durable/run! options body))))
        (reset! fail? false)
        (let [result (durable/run! options body)]
          (is (= :completed (:status result)))
          (is (= :completed (:value result)))
          (is (= "run\n" (slurp log))))))))

(deftest a-reused-pid-is-not-the-owner
  (with-directory
    (fn [root]
      (let [parent (.orElse (.parent (java.lang.ProcessHandle/current)) nil)
            attempt {:type :durable/attempt :id "job" :name "job" :attempt 1 :run-id "run-1"
                     :pid (.pid parent)}]
        (write-journal! root "job" [(assoc attempt :pid-started "2000-01-01T00:00:00Z")])
        (is (= :interrupted (:status (durable/status {:root root :id "job"}))))
        (when (.isPresent (.startInstant (.info parent)))
          (write-journal! root "own" [(assoc attempt :id "own"
                                             :pid-started (str (.get (.startInstant (.info parent)))))])
          (is (= :running (:status (durable/status {:root root :id "own"})))))))))

(defn- resume-run [root cwd]
  (durable/run! {:name "job" :id "job" :root root :on-interrupt :resume-session}
                #(task/agent! % {:key :implement}
                              {:provider :claude :cwd cwd :prompt "Implement the plan"}
                              {:binary fixture/fixture-binary})))

(defn- seen [cwd] (json/read-str (slurp (io/file cwd "seen.json"))))

(deftest resume-session-without-a-session-retries
  (fixture/with-fixture [cwd {"text" "finished"}]
    (with-directory
      (fn [root]
        (write-journal! root "job" (dead-attempt 1 [:implement]))
        (is (= :completed (:status (resume-run root cwd))))
        (is (= "Implement the plan" (get (seen cwd) "stdin")))
        (is (not (some #{"--resume"} (get (seen cwd) "argv"))))))))

(deftest a-resumed-session-survives-another-interruption
  (fixture/with-fixture [cwd {"text" "finished"}]
    (with-directory
      (fn [root]
        (let [session {:provider :claude :id "synthetic-session"}]
          (write-journal! root "job"
                          (concat (dead-attempt 1 [:implement])
                                  [{:type :step/session :path [:implement] :session session}]
                                  [(first (dead-attempt 2))
                                   {:type :step/started :path [:implement] :attempt 2
                                    :resumed-session session}]))
          (is (= session (get-in (durable/status {:root root :id "job"}) [:steps [:implement] :session])))
          (is (= :completed (:status (resume-run root cwd))))
          (is (= durable/resume-note (get (seen cwd) "stdin")))
          (is (= ["--resume" "synthetic-session"]
                 (take 2 (drop-while #(not= "--resume" %) (get (seen cwd) "argv"))))))))))

(deftest a-resumed-agent-step-keeps-its-context
  (fixture/with-fixture [cwd {"text" "finished"}]
    (with-directory
      (fn [root]
        (let [rules (str (io/file root "house.md"))
              session {:provider :claude :id "synthetic-session"}
              _ (spit rules "House secret.\n")
              _ (write-journal! root "job" (concat (dead-attempt 1 [:implement])
                                                   [{:type :step/session :path [:implement] :session session}]))
              result (durable/run! {:name "job" :id "job" :root root :on-interrupt :resume-session}
                                   #(task/agent! % {:key :implement}
                                                 {:provider :claude :cwd cwd :prompt "Implement the plan"
                                                  :context {:mode :hermetic :house-rules [rules]}}
                                                 {:binary fixture/fixture-binary}))
              argv (get (seen cwd) "argv")
              journal (slurp (io/file root "job" "journal.edn"))]
          (is (= :completed (:status result)))
          (is (= durable/resume-note (get (seen cwd) "stdin")))
          (is (= ["--resume" "synthetic-session"] (take 2 (drop-while #(not= "--resume" %) argv))))
          (is (= "" (second (drop-while #(not= "--setting-sources" %) argv))) "the resumed turn is still sealed")
          (is (some #{"--append-system-prompt-file"} argv))
          (is (= [{:path rules :bytes 14}] (get-in result [:value :context :house-rules])))
          (is (clojure.string/includes? journal (pr-str rules)) "the journal records the context report")
          (is (not (clojure.string/includes? journal "House secret.")) "but not the files' contents")
          (is (not (clojure.string/includes? journal (pr-str (System/getenv "PATH"))))
              "and variable names, never their values"))))))

;; Crash simulation: a separate host process runs the workflow and is killed
;; while an agent step is in flight.

(defn- host-command [code]
  (let [command (.orElse (.command (.info (java.lang.ProcessHandle/current))) nil)]
    (if (System/getProperty "babashka.version")
      [(or command "bb") "-cp" "src" "-e" code]
      [(or command "java") "-cp" (System/getProperty "java.class.path") "clojure.main" "-e" code])))

(defn- crash-code [root marker cwd]
  (format "(require '[clajent.durable :as durable] '[clajent.task :as task])
(durable/run! {:name \"crash\" :id \"job\" :root %s}
  (fn [ctx]
    (task/run! ctx {:key :plan} (fn [_] (spit %s \"plan\\n\" :append true) {:steps 2}))
    (task/agent! ctx {:key :implement} {:provider :claude :cwd %s :prompt \"Implement the plan\"}
                 {:binary %s})
    :done))"
          (pr-str root) (pr-str marker) (pr-str cwd) (pr-str fixture/fixture-binary)))

(defn- copy-tree! [from to]
  (doseq [^java.io.File file (file-seq (io/file from)) :when (.isFile file)]
    (let [target (io/file to (str (.relativize (.toPath (io/file from)) (.toPath file))))]
      (io/make-parents target)
      (io/copy file target))))

(deftest a-killed-host-resumes-with-each-interrupt-policy
  (fixture/with-fixture [crash-cwd {"mode" "gated"}]
    (with-directory
      (fn [root]
        (let [marker (str (io/file root "plan-runs"))
              host (.start (doto (ProcessBuilder. ^java.util.List (host-command (crash-code root marker crash-cwd)))
                             (.redirectErrorStream true)
                             (.redirectOutput (io/file root "host.log"))))
              options {:root root :id "job"}]
          (try
            (wait-for #(some (fn [record] (= :step/session (:type record)))
                             (durable/journal options)))
            (finally
              (.destroyForcibly host)
              (.waitFor host)
              ;; The orphaned provider double exits once released.
              (spit (io/file crash-cwd "release") "")
              (wait-for #(not (fixture/fixture-alive? crash-cwd)))))
          (let [status (durable/status options)]
            (is (= :interrupted (:status status)))
            (is (nil? (:stopped-at status)) "SIGKILL runs no shutdown hook, so no stop is recorded")
            (is (= :completed (get-in status [:steps [:plan] :status])))
            (is (= {:path [:implement] :starts 1 :interrupted 1 :status :interrupted
                    :session {:provider :claude :id "synthetic-session"}}
                   (get-in status [:steps [:implement]])))
            (is (= "plan\n" (slurp marker))))
          (doseq [policy [:retry :resume-session :fail]]
            (testing (str policy)
              (with-directory
                (fn [copy]
                  (copy-tree! root copy)
                  (fixture/with-fixture [cwd {"text" "finished"}]
                    (let [plans (atom 0)
                          result (durable/run!
                                  {:name "crash" :id "job" :root copy :on-interrupt policy}
                                  (fn [ctx]
                                    (task/run! ctx {:key :plan} (fn [_] (swap! plans inc) {:steps 2}))
                                    (task/agent! ctx {:key :implement}
                                                 {:provider :claude :cwd cwd :prompt "Implement the plan"}
                                                 {:binary fixture/fixture-binary})))
                          seen (when (.exists (io/file cwd "seen.json"))
                                 (json/read-str (slurp (io/file cwd "seen.json"))))]
                      (is (zero? @plans))
                      (case policy
                        :retry
                        (do (is (= :completed (:status result)))
                            (is (= "Implement the plan" (get seen "stdin")))
                            (is (not (some #{"--resume"} (get seen "argv")))))
                        :resume-session
                        (do (is (= :completed (:status result)))
                            (is (= durable/resume-note (get seen "stdin")))
                            (is (= ["--resume" "synthetic-session"]
                                   (take 2 (drop-while #(not= "--resume" %) (get seen "argv"))))))
                        :fail
                        (do (is (= :failed (:status result)))
                            (is (= {:kind :durable-interrupted :path [:implement]
                                    :session {:provider :claude :id "synthetic-session"}}
                                   (get-in result [:error :data])))
                            (is (nil? seen)))))))))))))))

(defn- holder-code [root ready release]
  (format "(require '[clajent.durable :as durable])
(durable/run! {:name \"held\" :id \"job\" :root %s}
  (fn [_]
    (spit %s \"\")
    (while (not (.exists (java.io.File. %s))) (Thread/sleep 20))
    :held))"
          (pr-str root) (pr-str ready) (pr-str release)))

(deftest another-process-cannot-start-a-held-run
  (with-directory
    (fn [root]
      (let [ready (str (io/file root "ready"))
            release (str (io/file root "release"))
            host (.start (doto (ProcessBuilder. ^java.util.List (host-command (holder-code root ready release)))
                           (.redirectErrorStream true)
                           (.redirectOutput (io/file root "host.log"))))
            options {:name "held" :id "job" :root root}]
        (try
          (wait-for #(.exists (io/file ready)))
          (is (= :running (:status (durable/status options))))
          (testing "the owner lock refuses even before the attempt record is visible"
            (spit (io/file root "job" "journal.edn") "")
            (is (= :durable-running (:kind (error-data #(durable/run! options (fn [_] :second)))))))
          (finally
            (spit release "")
            (.waitFor host)))
        (is (= :completed (:status (durable/run! options (fn [_] :second)))))))))

(deftest a-host-stopped-by-a-signal-records-the-stop
  (with-directory
    (fn [root]
      (let [ready (str (io/file root "ready"))
            host (.start (doto (ProcessBuilder. ^java.util.List (host-command (holder-code root ready (str (io/file root "never")))))
                           (.redirectErrorStream true)
                           (.redirectOutput (io/file root "host.log"))))
            options {:name "held" :id "job" :root root}]
        (try
          (wait-for #(.exists (io/file ready)))
          (.destroy host)
          (is (.waitFor host 60 java.util.concurrent.TimeUnit/SECONDS))
          (finally (.destroyForcibly host)))
        (let [status (durable/status options)]
          (is (= :interrupted (:status status)))
          (is (string? (:stopped-at status)) "SIGTERM runs the shutdown hook, which records the stop")
          (is (= [:durable/attempt :durable/stopped] (mapv :type (durable/journal options)))))
        (let [result (durable/run! options (fn [_] :second))]
          (is (= :completed (:status result)))
          (is (nil? (:stopped-at result)) "a new attempt is not stopped"))))))

(deftest a-stop-marks-only-the-attempt-that-was-running
  (with-directory
    (fn [root]
      (let [stopped-at #(:stopped-at (durable/status {:root root :id %}))]
        (write-journal! root "stopped" (conj (dead-attempt 1 [:work]) {:type :durable/stopped :attempt 1}))
        (is (= "2026-10-29T00:00:00Z" (stopped-at "stopped")))
        (write-journal! root "earlier" (conj (dead-attempt 1 [:work]) {:type :durable/stopped :attempt 0}))
        (is (nil? (stopped-at "earlier")))
        (write-journal! root "finished" (conj (dead-attempt 1 [:work])
                                              {:type :durable/finished :status :failed :run-id "run-1"}
                                              {:type :durable/stopped :attempt 1}))
        (is (= [:failed nil] ((juxt :status :stopped-at) (durable/status {:root root :id "finished"}))))
        (write-journal! root "again" (concat (dead-attempt 1 [:work]) [{:type :durable/stopped :attempt 1}]
                                             (dead-attempt 2 [:work])))
        (is (nil? (stopped-at "again")))))))

(deftest a-delayed-stop-hook-marks-only-its-own-attempt
  ;; A shutdown hook can run after its attempt has finished and released the
  ;; owner lock (removing the hook fails once shutdown has begun), when the
  ;; run has a new owner.
  (with-directory
    (fn [root]
      (let [other (let [p (.start (ProcessBuilder. ^java.util.List ["true"]))] (.waitFor p) (.pid p))
            hook! (fn [id attempt]
                    (let [drt {:file (io/file root id "journal.edn") :attempt attempt :stopping (atom nil)}]
                      (#'clajent.internal.durable/stopping! drt)
                      @(:stopping drt)))
            stops #(filterv (comp #{:durable/stopped} :type) (durable/journal {:root root :id %}))]
        (testing "another process owns the next attempt"
          (write-journal! root "next" (concat (dead-attempt 1 [:work])
                                              [{:type :durable/finished :status :completed :run-id "run-1"}
                                               {:type :durable/attempt :id "job" :name "job" :attempt 2 :pid other :run-id "run-2"}
                                               {:type :step/started :path [:work] :attempt 2}]))
          (is (= :skipped (hook! "next" 1)))
          (is (= [] (stops "next")))
          (is (= [:interrupted nil] ((juxt :status :stopped-at) (durable/status {:root root :id "next"})))
              "so the new owner dying still reads as a crash"))
        (testing "another process recorded the same attempt, as when this one died before recording it"
          (write-journal! root "same" [{:type :durable/attempt :id "job" :name "job" :attempt 1 :pid other :run-id "run-1"}])
          (is (= :skipped (hook! "same" 1)))
          (is (= [] (stops "same"))))
        (testing "a later attempt in this process"
          (write-journal! root "later" (concat (dead-attempt 1 [:work]) (dead-attempt 2 [:work])))
          (is (= :skipped (hook! "later" 1)))
          (is (= [] (stops "later"))))
        (testing "its own attempt, still running"
          (write-journal! root "own" (dead-attempt 1 [:work]))
          (is (= :recorded (hook! "own" 1)))
          (is (= [{:type :durable/stopped :attempt 1 :pid (.pid (java.lang.ProcessHandle/current))}]
                 (mapv #(dissoc % :at) (stops "own"))))
          (is (string? (:stopped-at (durable/status {:root root :id "own"})))))))))

;; Failed agent results

(defn- set-fixture! [cwd settings]
  (spit (io/file cwd "fixture.json") (json/write-str settings)))

(defn- agent-run [root provider cwd & [run-options step-options]]
  (durable/run! (merge {:name "job" :id "job" :root root} run-options)
                #(task/agent! % (merge {:key :implement} step-options) (fixture/request provider cwd)
                              {:binary fixture/fixture-binary})))

(deftest the-default-retries-capacity-and-keeps-invalid-schema
  (is (= #{:timed-out :cancelled :capacity :usage-limit :timeout :protocol} durable/default-on-failure))
  (fixture/with-fixture [cwd {"mode" "capacity"}]
    (with-directory
      (fn [root]
        (let [failed (agent-run root :claude cwd)]
          (is (= :completed (:status failed)))
          (is (= :capacity (get-in failed [:value :error :kind])))
          (is (= {:status :failed :result-status :failed :failures 1 :starts 1 :interrupted 0}
                 (select-keys (get-in failed [:steps [:implement]])
                              [:status :result-status :failures :starts :interrupted])))
          (is (= :capacity (get-in failed [:steps [:implement] :error :kind]))))
        (set-fixture! cwd {"text" "fixed"})
        (let [result (agent-run root :claude cwd)]
          (is (= "fixed" (get-in result [:value :text])))
          (is (= :completed (get-in result [:steps [:implement] :status])))))))
  (fixture/with-fixture [cwd {"mode" "invalid-schema"}]
    (with-directory
      (fn [root]
        (let [failed (agent-run root :codex cwd)]
          (is (= :invalid-schema (get-in failed [:value :error :kind])))
          (is (= :completed (get-in failed [:steps [:implement] :status]))))
        (set-fixture! cwd {"text" "fixed"})
        (let [result (agent-run root :codex cwd)]
          (is (= :invalid-schema (get-in result [:value :error :kind])))
          (is (= 1 (get-in result [:steps [:implement] :starts]))))))))

(deftest a-usage-limited-step-reruns-without-using-up-its-restarts
  (fixture/with-fixture [cwd {"mode" "usage-limit"}]
    (with-directory
      (fn [root]
        (testing "each rerun before the limit resets runs the step again, past the restart limit of 3"
          (doseq [starts [1 2 3 4 5]]
            (let [failed (agent-run root :claude cwd)]
              (is (= :usage-limit (get-in failed [:value :error :kind])))
              (is (= {:status :failed :result-status :failed :starts starts :interrupted 0}
                     (select-keys (get-in failed [:steps [:implement]])
                                  [:status :result-status :failures :starts :interrupted]))
                  "journaled as failed, with no :failures counted"))))
        (set-fixture! cwd {"text" "fixed"})
        (let [result (agent-run root :claude cwd)]
          (is (= "fixed" (get-in result [:value :text])))
          (is (= {:status :completed :starts 6} (select-keys (get-in result [:steps [:implement]]) [:status :starts]))))))))

(deftest on-failure-keep-retry-and-kind-sets
  (testing ":keep stores a capacity failure"
    (fixture/with-fixture [cwd {"mode" "capacity"}]
      (with-directory
        (fn [root]
          (agent-run root :claude cwd {:on-failure :keep})
          (set-fixture! cwd {"text" "fixed"})
          (is (= :capacity (get-in (agent-run root :claude cwd {:on-failure :keep})
                                   [:value :error :kind])))))))
  (testing "a per-step :retry reruns an invalid-schema failure"
    (fixture/with-fixture [cwd {"mode" "invalid-schema"}]
      (with-directory
        (fn [root]
          (is (= :failed (get-in (agent-run root :codex cwd {} {:on-failure :retry})
                                 [:steps [:implement] :status])))
          (set-fixture! cwd {"text" "fixed"})
          (is (= "fixed" (get-in (agent-run root :codex cwd {} {:on-failure :retry})
                                 [:value :text])))))))
  (testing "a set retries only the kinds and statuses it names"
    (fixture/with-fixture [cwd {"mode" "invalid-schema"}]
      (with-directory
        (fn [root]
          (is (= :failed (get-in (agent-run root :codex cwd {:on-failure #{:invalid-schema}})
                                 [:steps [:implement] :status]))))))
    (fixture/with-fixture [cwd {"mode" "capacity"}]
      (with-directory
        (fn [root]
          (is (= :completed (get-in (agent-run root :claude cwd {:on-failure #{:invalid-schema}})
                                    [:steps [:implement] :status])))))))
  (with-directory
    (fn [root]
      (is (= :invalid-input (:kind (error-data #(durable/run! {:name "x" :id "x" :root root
                                                               :on-failure :sometimes}
                                                              identity))))))))

(deftest retried-failures-share-the-restart-limit
  (fixture/with-fixture [cwd {"mode" "capacity"}]
    (with-directory
      (fn [root]
        ;; One interrupted start plus one retried failure exceed a limit of 1.
        (write-journal! root "job" (dead-attempt 1 [:implement]))
        (let [options {:restart-limit 1}]
          (is (= :failed (get-in (agent-run root :claude cwd options) [:steps [:implement] :status])))
          (set-fixture! cwd {"text" "fixed"})
          (let [limited (agent-run root :claude cwd options)]
            (is (= :failed (:status limited)))
            (is (= {:kind :durable-restart-limit :path [:implement] :interrupted 1 :failures 1
                    :restart-limit 1}
                   (get-in limited [:error :data]))))
          (testing "forget! clears the counts"
            (is (true? (durable/forget! {:root root :id "job"} [:implement])))
            (is (= "fixed" (get-in (agent-run root :claude cwd options) [:value :text])))))))))

(deftest forget-reruns-a-stored-step
  (with-directory
    (fn [root]
      (let [calls (atom 0)
            options {:name "job" :id "job" :root root}
            body (fn [ctx] (task/run! ctx {:key :work} (fn [_] (swap! calls inc))))]
        (is (nil? (durable/forget! options [:work])))
        (is (= 1 (:value (durable/run! options body))))
        (is (= 1 (:value (durable/run! options body))))
        (is (nil? (durable/forget! options [:unknown])))
        (is (true? (durable/forget! options [:work])))
        (is (nil? (get-in (durable/status options) [:steps [:work]])))
        (is (= 2 (:value (durable/run! options body))))
        (is (= :invalid-input (:kind (error-data #(durable/forget! options :work)))))
        (testing "refused while a live process owns the run"
          (let [held (future (durable/run! options
                                           (fn [ctx]
                                             (body ctx)
                                             (durable/gate! ctx {:key :go :message "Go?" :choices ["yes"]
                                                                 :wait-ms 30000}))))]
            (wait-for #(= :pending (get-in (durable/status options) [:gates [:go] :status])))
            (is (= :durable-running (:kind (error-data #(durable/forget! options [:work])))))
            (is (true? (durable/respond! options [:go] "yes")))
            (is (= "yes" (:value (deref held 10000 ::timeout))))))))))

(deftest forgetting-a-step-clears-its-children-and-gates
  (with-directory
    (fn [root]
      (let [calls (atom [])
            options {:name "job" :id "job" :root root}
            body (fn [ctx]
                   (task/run! ctx {:key :outer}
                              (fn [child]
                                (swap! calls conj :outer)
                                (let [inner (task/run! child {:key :inner}
                                                       (fn [_] (swap! calls conj :inner) 1))]
                                  {:inner inner
                                   :choice (durable/gate! child {:key :approve :message "Approve?"
                                                                 :choices ["yes" "no"]})}))))]
        (is (= :waiting (:status (durable/run! options body))))
        (is (true? (durable/respond! options [:outer :approve] "yes")))
        (is (= {:inner 1 :choice "yes"} (:value (durable/run! options body))))
        (reset! calls [])
        (is (true? (durable/forget! options [:outer])))
        (let [status (durable/status options)]
          (is (= {} (:steps status)))
          (is (= {} (:gates status))))
        (is (= :waiting (:status (durable/run! options body))))
        (is (= [:outer :inner] @calls))))))

(deftest a-journal-read-failure-releases-the-run
  (with-directory
    (fn [root]
      (let [options {:name "job" :id "job" :root root}
            journal (io/file root "job" "journal.edn")]
        ;; A directory in place of the journal makes the read throw.
        (.mkdirs journal)
        (is (thrown? Exception (durable/run! options (fn [_] :never))))
        (.delete journal)
        (is (= :completed (:status (durable/run! options (fn [_] :ok)))))))))
