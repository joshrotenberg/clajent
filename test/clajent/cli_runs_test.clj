(ns clajent.cli-runs-test
  (:require [clajent.cli-support :refer [cj! cut-journal! in-dir recipe!]]
            [clajent.cli.api :as api]
            [clajent.cli.runs :as runs]
            [clajent.cli.skills :as skills]
            [clajent.durable :as durable]
            [clajent.tools-test-support :refer [with-directory error-data]]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def calls "Steps the steps recipe ran." (atom []))
(def fail? "Whether the steps recipe's second step throws." (atom false))

(defn- with-runs
  "Call (f dir root) with an empty user layer and durable runs kept under root;
  dir is the directory cj runs in."
  [f]
  (with-directory
    (fn [tmp]
      (let [dir (str tmp "/project") root (str tmp "/runs")]
        (.mkdirs (io/file dir))
        (with-redefs [skills/config-dir (constantly (io/file tmp "user"))
                      runs/root (constantly root)]
          (f dir root))))))

(defn- id-of [err] (second (re-find #"(?m)^cj: durable run (\S+)$" err)))

(defn- value [{:keys [out]}] (edn/read-string out))

(def plain
  (str "(ns t.runs-plain \"Plain.\" {:cj/args [{:name :n :type :int :positional true :required true}]}\n"
       "  (:require [clajent.cli.runs :as runs]))\n"
       "(defn -main [{:keys [n]}] {:n n :durable? (some? (runs/context))})\n"))

(deftest durable-flag-and-metadata
  (with-runs
    (fn [dir root]
      (recipe! (str dir "/.cj") "plain" plain)
      (recipe! (str dir "/.cj") "meta"
               (str "(ns t.runs-meta \"Durable by metadata.\" {:cj/durable true}\n"
                    "  (:require [clajent.cli.runs :as runs]))\n"
                    "(defn -main [& args] {:args (vec args) :durable? (some? (runs/context))})\n"))
      (testing "without --durable or :cj/durable a recipe runs as before"
        (let [r (cj! dir "run" "plain" "4")]
          (is (= {:n 4 :durable? false} (value r)))
          (is (= "" (:err r)))
          (is (= [] (durable/runs root)))))
      (testing "--durable journals the run, passes the recipe its context, and prints the id on stderr first"
        (let [r (cj! dir "run" "plain" "--durable" "4")
              id (id-of (:err r))]
          (is (= {:n 4 :durable? true} (value r)))
          (is (re-matches #"plain-\d{8}-\d{6}-[0-9a-f]{6}" id))
          (is (str/starts-with? (:err r) (str "cj: durable run " id "\n")))
          (is (= {:status :completed :input {:recipe "plain" :args ["4"] :cwd dir}}
                 (select-keys (durable/status {:root root :id id}) [:status :input])))))
      (testing ":cj/durable true makes every run durable"
        (let [r (cj! dir "run" "meta" "a" "b")]
          (is (= {:args ["a" "b"] :durable? true} (value r)))
          (is (= ["a" "b"] (get-in (durable/status {:root root :id (id-of (:err r))}) [:input :args]))))
        (is (str/includes? (:out (cj! dir "doc" "meta")) "Durable: every run is journaled")))
      (testing "arguments are checked before a run is created"
        (is (= :invalid-input (:kind (error-data #(cj! dir "run" "plain" "x" "--durable")))))
        (is (= 2 (count (durable/runs root)))))
      (testing "--help with --durable prints the docs and starts no run"
        (doseq [args [["--durable" "--help"] ["-h" "--durable"]]]
          (let [r (apply cj! dir "run" "plain" args)]
            (is (str/includes? (:out r) "Usage: cj run plain") (pr-str args))
            (is (= "" (:err r)))))
        (is (str/includes? (:out (cj! dir "run" "meta" "--help")) "Durable: every run is journaled"))
        (is (= 2 (count (durable/runs root))))))))

(deftest step-outside-a-durable-run
  (with-runs
    (fn [_ root]
      (is (nil? (runs/context)))
      (is (= 3 (runs/step :k (fn [] 3))) "calls f directly")
      (is (false? (runs/step :k (fn [] (runs/retry?)))))
      (is (= [] (durable/runs root)) "and journals nothing"))))

(deftest durable-results-are-realized-in-the-run
  (with-runs
    (fn [dir root]
      (recipe! (str dir "/.cj") "lazy"
               (str "(ns t.runs-lazy \"Lazy steps.\" {:cj/durable true}\n"
                    "  (:require [clajent.cli.runs :as runs]))\n"
                    "(defn -main [& _]\n"
                    "  {:steps (for [n [1 2]] (runs/step [:n n] (fn [] (swap! clajent.cli-runs-test/calls conj n) (* n 10))))\n"
                    "   :keys (keys {:a 1})})\n"))
      (recipe! (str dir "/.cj") "handle"
               "(ns t.runs-handle \"Returns a handle.\" {:cj/durable true})\n(defn -main [& _] {:file (java.io.File. \"x\")})\n")
      (reset! calls [])
      (let [r (cj! dir "run" "lazy")
            id (id-of (:err r))
            status (durable/status {:root root :id id})]
        (testing "steps a lazy result calls run inside the run and are journaled"
          (is (= "{:steps (10 20), :keys (:a)}\n" (:out r)) "printed as a non-durable run prints it")
          (is (= [1 2] @calls))
          (is (= {[[:n 1]] :completed [[:n 2]] :completed} (update-vals (:steps status) :status)))
          (is (= {:steps '(10 20) :keys '(:a)} (:value status)) "the result is journaled"))
        (testing "resuming it prints the stored result"
          (reset! calls [])
          (is (= {:steps '(10 20) :keys '(:a)} (value (cj! dir "resume" id))))
          (is (= [] @calls))))
      (testing "a result that is not plain EDN is printed, not journaled"
        (let [r (cj! dir "run" "handle")
              status (durable/status {:root root :id (id-of (:err r))})]
          (is (= 0 (:status r)))
          (is (str/includes? (:out r) "java.io.File"))
          (is (= :completed (:status status)))
          (is (nil? (:value status)))
          (testing "and resuming it says it stored none"
            (let [r (cj! dir "resume" (id-of (:err r)))]
              (is (= "" (:out r)))
              (is (str/includes? (:err r) "already completed; it stored no result, since its result was nil or not plain EDN")))))))))

(deftest printed-results-are-not-printed-on-resume-either
  (with-runs
    (fn [dir root]
      (recipe! (str dir "/.cj") "printed"
               (str "(ns t.runs-printed \"Prints CSV.\" {:cj/durable true})\n"
                    "(defn -main [& _] (print \"a,b\\n\") (with-meta {:status :interrupted :rows [1 2]} {:cj/printed true}))\n"))
      (let [r (cj! dir "run" "printed")
            id (id-of (:err r))]
        (testing "a durable run keeps the :cj/printed mark through the run, so cj prints only the recipe's output"
          (is (= "a,b\n" (:out r)))
          (is (= 1 (:status r)))
          (is (str/ends-with? (:err r) "cj: recipe reported :status :interrupted\n")))
        (testing "the journal keeps the mark with the result"
          (is (= {:status :completed :value {::runs/printed {:status :interrupted :rows [1 2]}}}
                 (select-keys (durable/status {:root root :id id}) [:status :value]))))
        (testing "resuming it prints nothing on stdout and exits as the run did"
          (let [r (cj! dir "resume" id)]
            (is (= "" (:out r)))
            (is (= 1 (:status r)))
            (is (= (str "cj: durable run " id " already completed; its recipe printed its own output when it ran, so cj prints nothing\n"
                        "cj: recipe reported :status :interrupted\n")
                   (:err r)))))))))

(deftest repl-run-recipe-runs-durably-as-cj-run-does
  (with-runs
    (fn [dir root]
      (recipe! (str dir "/.cj") "plain" plain)
      (recipe! (str dir "/.cj") "meta"
               (str "(ns t.runs-meta \"Durable by metadata.\" {:cj/durable true}\n"
                    "  (:require [clajent.cli.runs :as runs]))\n"
                    "(defn -main [& args] {:args (vec args) :durable? (some? (runs/context))})\n"))
      (let [run (fn [& args]
                  (let [err (java.io.StringWriter.)
                        result (binding [*err* err] (in-dir dir #(apply api/run-recipe args)))]
                    [result (id-of (str err))]))]
        (is (= [{:n 4 :durable? false} nil] (run "plain" {:n 4})))
        (let [[result id] (run "plain" {:n 4 :durable true})]
          (is (= {:n 4 :durable? true} result))
          (is (= ["--n=4"] (get-in (durable/status {:root root :id id}) [:input :args]))))
        (let [[result id] (run "meta" ["a"])]
          (is (= {:args ["a"] :durable? true} result))
          (is (= :completed (:status (durable/status {:root root :id id})))))
        (is (= 2 (count (durable/runs root))))))))

(deftest lists-runs
  (with-runs
    (fn [dir root]
      (recipe! (str dir "/.cj") "plain" plain)
      (recipe! (str dir "/.cj") "boom"
               "(ns t.runs-boom \"Fails.\" {:cj/durable true})\n(defn -main [& _] (throw (ex-info \"boom\" {:kind :boom})))\n")
      (let [done (id-of (:err (cj! dir "run" "plain" "--durable" "1")))
            data (error-data #(cj! dir "run" "boom"))
            failed (:run-id data)
            other (str (io/file (.getParentFile (io/file dir)) "elsewhere"))]
        (testing "a failed run throws with its :run-id, and no resume hint when it kept no progress"
          (is (= :boom (:kind data)))
          (is (string? failed))
          (is (not (contains? data :hint))))
        (recipe! (str other "/.cj") "plain" plain)
        (let [elsewhere (id-of (:err (cj! other "run" "plain" "--durable" "2")))
              here (value (cj! dir "runs"))
              all (value (cj! dir "runs" "--all"))]
          (testing "cj runs lists the runs started in this directory, newest first"
            (is (= [failed done] (mapv :id here)))
            (is (= {:id done :recipe "plain" :args ["1"] :cwd dir :status :completed}
                   (select-keys (second here) [:id :recipe :args :cwd :status])))
            (is (= {:recipe "boom" :status :failed :error "boom"} (select-keys (first here) [:recipe :status :error])))
            (is (every? #(and (string? (:started-at %)) (string? (:updated-at %))) here))
            (is (not-any? :gates here)))
          (testing "--all lists the runs of every directory"
            (is (= #{failed done elsewhere} (set (map :id all))))
            (is (= other (:cwd (first (filter #(= elsewhere (:id %)) all)))))))
        (is (= :invalid-input (:kind (error-data #(cj! dir "runs" "--nope")))))))))

(deftest resume-reruns-with-the-recorded-arguments
  (with-runs
    (fn [dir root]
      (recipe! (str dir "/.cj") "steps"
               (str "(ns t.runs-steps \"Two steps.\" {:cj/durable true\n"
                    "  :cj/args [{:name :n :type :int :positional true :required true}]}\n"
                    "  (:require [clajent.cli.runs :as runs]))\n"
                    "(defn -main [{:keys [n]}]\n"
                    "  (let [a (runs/step :a (fn [] (swap! clajent.cli-runs-test/calls conj [:a n]) (* n 10)))]\n"
                    "    (runs/step :b (fn [] (swap! clajent.cli-runs-test/calls conj [:b n (runs/retry?)])\n"
                    "                    (when @clajent.cli-runs-test/fail? (throw (ex-info \"b failed\" {:kind :test})))\n"
                    "                    {:sum (+ a 1)}))))\n"))
      (reset! calls [])
      (reset! fail? true)
      (let [data (error-data #(cj! dir "run" "steps" "4"))
            id (:run-id data)]
        (is (= :test (:kind data)))
        (is (= (str "cj resume " id) (:hint data)) "a run with a completed step hints at resuming it")
        (is (= [[:a 4] [:b 4 false]] @calls))
        (is (= :failed (:status (durable/status {:root root :id id}))))
        (reset! calls [])
        (reset! fail? false)
        (testing "resume runs the recipe with the arguments it started with, and completed steps return their stored values"
          (let [r (cj! dir "resume" id)]
            (is (= {:sum 41} (value r)))
            (is (= 0 (:status r)))
            (is (= [[:b 4 true]] @calls) "the step an earlier attempt started is a retry")))
        (is (= {:id id :status :completed} (select-keys (first (value (cj! dir "runs"))) [:id :status])))
        (is (= 2 (:attempts (durable/status {:root root :id id}))))
        (testing "resuming a completed run prints its stored result without running the recipe"
          (reset! calls [])
          (reset! fail? true)
          (let [r (cj! dir "resume" id)]
            (is (= {:sum 41} (value r)))
            (is (= 0 (:status r)))
            (is (str/includes? (:err r) (str "cj: durable run " id " already completed"))))
          (is (= [] @calls))
          (is (= {:status :completed :attempts 2} (select-keys (durable/status {:root root :id id}) [:status :attempts])))
          (reset! fail? false))
        (testing "resume refuses another directory and an unknown id"
          (is (= {:kind :wrong-directory :cwd dir} (select-keys (error-data #(cj! root "resume" id)) [:kind :cwd])))
          (is (= :not-found (:kind (error-data #(cj! dir "resume" "no-such-run")))))
          (is (= :invalid-input (:kind (error-data #(cj! dir "resume"))))))))))

(deftest failed-runs-keep-the-recipe-error
  (with-runs
    (fn [dir root]
      (recipe! (str dir "/.cj") "ids"
               (str "(ns t.runs-ids \"Fails with its own :id.\" {:cj/durable true}\n"
                    "  (:require [clajent.cli.runs :as runs]))\n"
                    "(defn -main [& _] (runs/step :a (fn [] 1)) (throw (ex-info \"no comment\" {:kind :gone :id 77})))\n"))
      (recipe! (str dir "/.cj") "npe"
               "(ns t.runs-npe \"Fails without a message.\" {:cj/durable true})\n(defn -main [& _] (throw (NullPointerException.)))\n")
      (recipe! (str dir "/.cj") "limited"
               (str "(ns t.runs-limited \"A step that may not restart.\" {:cj/durable true}\n"
                    "  (:require [clajent.cli.runs :as runs] [clajent.task :as task]))\n"
                    "(defn -main [& _]\n"
                    "  (runs/step :a (fn [] 1))\n"
                    "  (task/run! (runs/context) {:key :b :restart-limit 0} (fn [_] 2)))\n"))
      (testing "the recipe's :id stays, and the run's id is :run-id"
        (let [data (error-data #(cj! dir "run" "ids"))]
          (is (= {:kind :gone :id 77} (select-keys data [:kind :id])))
          (is (re-matches #"ids-.*" (:run-id data)))
          (is (= (str "cj resume " (:run-id data)) (:hint data)))))
      (testing "an error without a message names its class"
        (let [e (try (cj! dir "run" "npe") nil (catch clojure.lang.ExceptionInfo e e))]
          (is (= (str "Durable run " (:run-id (ex-data e)) " failed: java.lang.NullPointerException") (ex-message e)))))
      (testing "a step past its restart limit gets no resume hint, since a resume fails the same way"
        (let [id (id-of (:err (cj! dir "run" "limited")))]
          (cut-journal! (io/file root id "journal.edn") #(= {:type :step/started :path [:b]} (select-keys % [:type :path])))
          (let [data (error-data #(cj! dir "resume" id))]
            (is (= {:kind :durable-restart-limit :run-id id} (select-keys data [:kind :run-id])))
            (is (not (contains? data :hint)))))))))

(deftest respond-then-resume
  (with-runs
    (fn [dir root]
      (recipe! (str dir "/.cj") "gated"
               (str "(ns t.runs-gated \"Asks before merging.\" {:cj/durable true}\n"
                    "  (:require [clajent.cli.runs :as runs] [clajent.durable :as durable]))\n"
                    "(defn -main [& _]\n"
                    "  {:choice (durable/gate! (runs/context) {:key :merge :message \"Merge?\" :choices [\"merge\" \"close\"]})})\n"))
      (let [r (cj! dir "run" "gated")
            id (id-of (:err r))
            gate {:gate [:merge] :message "Merge?" :choices ["merge" "close"]}]
        (testing "a run stopped at a gate prints its summary with the pending gate and exits 0"
          (is (= 0 (:status r)))
          (is (= {:id id :status :waiting :gates [gate] :hint (str "cj respond " id " GATE CHOICE, then cj resume " id)}
                 (select-keys (value r) [:id :status :gates :hint])))
          (is (= {:status :waiting :gates [gate]} (select-keys (first (value (cj! dir "runs"))) [:status :gates]))))
        (testing "respond refuses an unknown gate, and a choice not offered for a gate named by its key"
          (is (= {:kind :not-found :pending [[:merge]]} (select-keys (error-data #(cj! dir "respond" id ":other" "merge")) [:kind :pending])))
          (is (= :invalid-input (:kind (error-data #(cj! dir "respond" id ":merge" "maybe")))))
          (is (= :invalid-input (:kind (error-data #(cj! dir "respond" id ":merge"))))))
        (testing "respond answers from any directory by the gate's path"
          (is (= {:id id :gate [:merge] :choice "merge" :hint (str "cj resume " id)}
                 (value (cj! root "respond" id "[:merge]" "merge"))))
          (is (not (contains? (first (value (cj! dir "runs"))) :gates)))
          (is (= :not-found (:kind (error-data #(cj! dir "respond" id ":merge" "close"))))
              "an answered gate is no longer pending"))
        (testing "resume continues past the answered gate"
          (is (= {:choice "merge"} (value (cj! dir "resume" id))))
          (is (= :completed (:status (durable/status {:root root :id id})))))))))

(deftest a-recipe-that-goes-past-a-waiting-gate-prints-what-it-did
  (with-runs
    (fn [dir root]
      (recipe! (str dir "/.cj") "held"
               (str "(ns t.runs-held \"Merges one, holds one.\" {:cj/durable true}\n"
                    "  (:require [clajent.cli.runs :as runs] [clajent.durable :as durable]))\n"
                    "(defn -main [& _]\n"
                    "  (let [done (runs/step :one (fn [] {:pr 1 :state :merged}))\n"
                    "        held (try {:pr 2 :choice (durable/gate! (runs/context) {:key :pr-2 :message \"Merge 2?\" :choices [\"merge\" \"hold\"]})}\n"
                    "                  (catch clojure.lang.ExceptionInfo e\n"
                    "                    (if (= :durable-waiting (:kind (ex-data e))) {:pr 2 :state :held :gate (:gate (ex-data e))} (throw e))))]\n"
                    "    (if (:gate held)\n"
                    "      (throw (ex-info \"Waiting\" {:kind :durable-waiting :gate (:gate held) :cj/result {:prs [done held]}}))\n"
                    "      {:prs [done held]})))\n"))
      (let [r (cj! dir "run" "held")
            id (id-of (:err r))]
        (testing "the run waits at the gate, and its summary has what the recipe did first"
          (is (= 0 (:status r)))
          (is (= {:status :waiting :gates [{:gate [:pr-2] :message "Merge 2?" :choices ["merge" "hold"]}]
                  :result {:prs [{:pr 1 :state :merged} {:pr 2 :state :held :gate [:pr-2]}]}}
                 (select-keys (value r) [:status :gates :result]))))
        (testing "a resume after the answer completes with the recipe's value"
          (cj! dir "respond" id ":pr-2" "merge")
          (is (= {:prs [{:pr 1 :state :merged} {:pr 2 :choice "merge"}]} (value (cj! dir "resume" id))))
          (is (= :completed (:status (durable/status {:root root :id id})))))))))

(deftest a-recipe-that-goes-past-a-failure-fails-the-run-and-prints-what-it-did
  (with-runs
    (fn [dir root]
      (recipe! (str dir "/.cj") "partial"
               (str "(ns t.runs-partial \"Two parts, each a step; the second fails while fail? is set.\" {:cj/durable true}\n"
                    "  (:require [clajent.cli.runs :as runs]))\n"
                    "(defn- part [n]\n"
                    "  (try (runs/step [:part n] (fn [] (swap! clajent.cli-runs-test/calls conj n)\n"
                    "                              (when (and (= 2 n) @clajent.cli-runs-test/fail?) (throw (ex-info \"broken\" {:kind :test})))\n"
                    "                              {:part n}))\n"
                    "       (catch clojure.lang.ExceptionInfo e {:part n :failed (ex-message e)})))\n"
                    "(defn -main [& _]\n"
                    "  (let [parts [(part 1) (part 2)]]\n"
                    "    (if (some :failed parts)\n"
                    "      (throw (ex-info \"A part failed\" {:kind :parts-failed :cj/result {:parts parts :status :failed}}))\n"
                    "      {:parts parts})))\n"))
      (reset! calls [])
      (reset! fail? true)
      (let [r (cj! dir "run" "partial")
            id (id-of (:err r))]
        (testing "the run ends failed, and cj prints its summary with what the recipe did and exits 1"
          (is (= 1 (:status r)))
          (is (= {:id id :recipe "partial" :status :failed :error "A part failed" :hint (str "cj resume " id)
                  :result {:parts [{:part 1} {:part 2 :failed "broken"}] :status :failed}}
                 (select-keys (value r) [:id :recipe :status :error :hint :result])))
          (is (= :failed (:status (durable/status {:root root :id id}))))
          (is (str/includes? (:err r) "cj: recipe reported :status :failed")))
        (testing "cj resume runs it again, and only the step that failed runs"
          (reset! calls [])
          (reset! fail? false)
          (let [again (cj! dir "resume" id)]
            (is (= 0 (:status again)))
            (is (= {:parts [{:part 1} {:part 2}]} (value again)))
            (is (= [2] @calls))
            (is (= :completed (:status (durable/status {:root root :id id}))))))))))
