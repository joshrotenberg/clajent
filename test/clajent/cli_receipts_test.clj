(ns clajent.cli-receipts-test
  (:require [clajent.cli-support :refer [cj! issues-repo! recipe! run-id]]
            [clajent.cli.config :as config]
            [clajent.cli.receipts :as receipts]
            [clajent.cli.runs :as runs]
            [clajent.cli.skills :as skills]
            [clajent.core]
            [clajent.git]
            [clajent.tools-test-support :refer [with-directory write!]]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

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
        (write! repo "a.txt" "changed")
        (is (= {:revision head :dirty? true} (receipts/source-revision repo)))))))

(deftest provider-version
  (with-directory
    (fn [dir]
      (let [script (fn [name body] (doto (io/file (write! dir (str "bin/" name) (str "#!/bin/sh\n" body "\n")))
                                     (.setExecutable true)))
            version #(receipts/provider-version (str (io/file dir "bin" %)) dir)]
        (script "ok" "echo \"fake-cli 1.2.3 (double)\"; echo second line")
        (script "fails" "echo 9.9.9; exit 3")
        (script "silent" "true")
        (script "long" (str "printf '" (apply str (repeat 300 "v")) "\\n'"))
        (is (= "fake-cli 1.2.3 (double)" (version "ok")) "the first line")
        (is (= :unknown (version "fails")))
        (is (= :unknown (version "silent")))
        (is (= :unknown (version "missing")) "an executable that does not exist")
        (is (= 200 (count (version "long"))))
        (testing "a version is read once per executable"
          (script "ok" "echo \"fake-cli 2.0.0\"")
          (is (= "fake-cli 1.2.3 (double)" (version "ok"))))))))

(def turn-recipe
  (str "(ns t.receipts-turn \"Run one turn.\"\n"
       "  (:require [clajent.cli.turn :as turn] [clajent.git :as git]))\n"
       "(defn -main [& _]\n"
       "  (let [cwd (System/getProperty \"user.dir\")]\n"
       "    (select-keys (turn/run-turn! cwd {:prompt \"p\"}\n"
       "                                 {:base (git/resolve-commit cwd \"HEAD\") :fragment {:provider :claude}\n"
       "                                  :tier :default :no-gate true :user-settings false})\n"
       "                 [:status :session :attempts])))\n"))

(defn- read-all
  "Every EDN form in s."
  [s]
  (let [r (java.io.PushbackReader. (java.io.StringReader. s))]
    (vec (take-while #(not= ::eof %) (repeatedly #(edn/read {:eof ::eof} r))))))

(deftest cj-run-receipts-go-to-stderr
  (with-directory
    (fn [dir]
      (let [repo (issues-repo! dir)
            root (str dir "/runs")
            session {:provider :claude :id "s1"}
            cj (fn [& args]
                 (with-redefs [skills/config-dir (constantly (io/file dir "user"))
                               config/user-file (constantly (io/file dir "user" "cj.edn"))
                               runs/root (constantly root)
                               receipts/provider-version (constantly "claude 9.9.9 (double)")
                               clajent.core/run! (fn [_ & [{:keys [on-event]}]]
                                                   (when on-event
                                                     (on-event {:type :run-state :provider :claude
                                                                :data {:state :running :session-id "s1"}}))
                                                   {:status :completed :text "done" :session session})]
                   (apply cj! repo args)))
            expected {:status :completed :session session
                      :attempts [{:tier :default :provider :claude :status :completed :session session}]}]
        (recipe! (str repo "/.cj") "turned" turn-recipe)
        (testing "without --receipts stderr stays empty"
          (let [{:keys [out err status]} (cj "run" "turned")]
            (is (= 0 status))
            (is (= [expected] (read-all out)))
            (is (= "" err))))
        (testing "--receipts writes the turn's receipts on stderr and leaves stdout one EDN result"
          (let [{:keys [out err status]} (cj "run" "turned" "--receipts")
                rs (read-all err)]
            (is (= 0 status))
            (is (= [expected] (read-all out)))
            (is (= [:start :session :finish] (mapv :cj/receipt rs)))
            (is (every? #(= {:recipe "turned" :run nil} (select-keys % [:recipe :run])) rs))
            (is (= {:cwd repo :provider :claude :model nil :provider-version "claude 9.9.9 (double)"}
                   (select-keys (first rs) [:cwd :provider :model :provider-version])))
            (is (= session (:session (second rs)) (:session (peek rs))))))
        (testing "a durable run's receipts carry its id, after the line that names it"
          (let [{:keys [out err]} (cj "run" "turned" "--durable" "--receipts")
                id (run-id err)
                rs (read-all (subs err (count (str "cj: durable run " id "\n"))))]
            (is (= [expected] (read-all out)))
            (is (= [:start :session :finish] (mapv :cj/receipt rs)))
            (is (every? #(= {:recipe "turned" :run id} (select-keys % [:recipe :run])) rs))
            (testing "and cj resume takes --receipts"
              (let [{:keys [out err status]} (cj "resume" id "--receipts")]
                (is (= 0 status))
                (is (= [expected] (read-all out)) "a completed run prints its stored result")
                (is (str/includes? err "already completed"))
                (is (not (str/includes? err ":cj/receipt")) "and runs no turn")))))))))
