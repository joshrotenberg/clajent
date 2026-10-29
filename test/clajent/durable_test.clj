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
        (is (= {:kind :durable-restart-limit :path [:work] :interrupted 2 :restart-limit 1}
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
                                                            :wait-ms 30000})))]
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
