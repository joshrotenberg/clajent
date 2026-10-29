(ns clajent.cli-runs-test
  (:require [clajent.cli-support :refer [cj! recipe!]]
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
        (is (= 2 (count (durable/runs root))))))))

(deftest lists-runs
  (with-runs
    (fn [dir root]
      (recipe! (str dir "/.cj") "plain" plain)
      (recipe! (str dir "/.cj") "boom"
               "(ns t.runs-boom \"Fails.\" {:cj/durable true})\n(defn -main [& _] (throw (ex-info \"boom\" {:kind :boom})))\n")
      (let [done (id-of (:err (cj! dir "run" "plain" "--durable" "1")))
            data (error-data #(cj! dir "run" "boom"))
            failed (:id data)
            other (str (io/file (.getParentFile (io/file dir)) "elsewhere"))]
        (testing "a failed run throws with its id and a resume hint"
          (is (= :boom (:kind data)))
          (is (string? failed))
          (is (= (str "cj resume " failed) (:hint data))))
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
                    "    (runs/step :b (fn [] (swap! clajent.cli-runs-test/calls conj [:b n])\n"
                    "                    (when @clajent.cli-runs-test/fail? (throw (ex-info \"b failed\" {:kind :test})))\n"
                    "                    {:sum (+ a 1)}))))\n"))
      (reset! calls [])
      (reset! fail? true)
      (let [data (error-data #(cj! dir "run" "steps" "4"))
            id (:id data)]
        (is (= :test (:kind data)))
        (is (= [[:a 4] [:b 4]] @calls))
        (is (= :failed (:status (durable/status {:root root :id id}))))
        (reset! calls [])
        (reset! fail? false)
        (testing "resume runs the recipe with the arguments it started with, and completed steps return their stored values"
          (let [r (cj! dir "resume" id)]
            (is (= {:sum 41} (value r)))
            (is (= 0 (:status r)))
            (is (= [[:b 4]] @calls))))
        (is (= {:id id :status :completed} (select-keys (first (value (cj! dir "runs"))) [:id :status])))
        (is (= 2 (:attempts (durable/status {:root root :id id}))))
        (testing "resume refuses another directory and an unknown id"
          (is (= {:kind :wrong-directory :cwd dir} (select-keys (error-data #(cj! root "resume" id)) [:kind :cwd])))
          (is (= :not-found (:kind (error-data #(cj! dir "resume" "no-such-run")))))
          (is (= :invalid-input (:kind (error-data #(cj! dir "resume"))))))))))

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
