(ns clajent.cli-dispatch-test
  (:require [clajent.cli :as cli]
            [clajent.cli-support :refer [recipe!]]
            [clajent.cli.skills :as skills]
            [clajent.tools-test-support :refer [with-directory error-data]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest dispatch
  (is (= :unknown-command (:kind (error-data #(cli/dispatch ["no-such-command"])))))
  (is (= "cj run review-pr" (:hint (error-data #(cli/dispatch ["review-pr" "1"])))))
  (is (= :not-found (:kind (error-data #(cli/dispatch ["skills" "no-such-skill"])))))
  (is (= :not-found (:kind (error-data #(cli/dispatch ["run" "cj"]))))
      "a skill is not a recipe")
  (is (= :not-found (:kind (error-data #(cli/dispatch ["skills" "review-pr"]))))
      "a recipe is not a skill")
  (is (= (with-out-str (cli/dispatch ["doc" "review-pr"]))
         (with-out-str (cli/dispatch ["run" "review-pr" "--help"]))))
  (is (str/includes? (with-out-str (cli/dispatch ["doc" "review-pr"])) "Usage: cj run review-pr PR"))
  (is (str/includes? (with-out-str (cli/dispatch ["doc" "clajent.gh/pr-view"])) "(pr-view pr options)"))
  (is (= :invalid-input (:kind (error-data #(cli/dispatch ["doc"])))))
  (is (= :invalid-input (:kind (error-data #(cli/dispatch ["run" "review-pr" "x"])))))
  (is (str/includes? (with-out-str (cli/dispatch ["skills" "cj"])) "# cj"))
  (is (str/includes? (with-out-str (cli/dispatch ["skill" "cj"])) "# cj"))
  (is (str/includes? (with-out-str (cli/dispatch ["run"])) "work-issue"))
  (is (str/includes? (with-out-str (cli/dispatch ["help"])) "Usage:"))
  (is (str/includes? (with-out-str (cli/dispatch ["run" "--help"])) "Usage:"))
  (is (str/includes? (with-out-str (cli/dispatch ["skills" "-h"])) "Usage:"))
  (is (str/includes? (with-out-str (cli/dispatch ["config" "--help"])) "Usage:"))
  (is (= :invalid-input (:kind (error-data #(cli/dispatch ["config" "nope"]))))))

(deftest run-exit-status-follows-the-result
  (with-directory
    (fn [dir]
      (doseq [[recipe-name value] {"failed" {:status :failed} "cancelled" {:status :cancelled}
                                   "timed-out" {:status :timed-out} "interrupted" {:status :interrupted}
                                   "not-ok" {:ok? false}
                                   "done" {:status :completed :ok? true} "empty" nil "vector" [:failed]}]
        (recipe! dir recipe-name (str "(ns t.exit-" recipe-name " \"Exit.\")\n(defn -main [& _] " (pr-str value) ")")))
      (recipe! dir "throws" "(ns t.exit-throws \"Exit.\")\n(defn -main [& _] (throw (ex-info \"boom\" {:kind :boom})))")
      (doseq [[recipe-name status] {"printed-interrupted" :interrupted "printed-done" :completed}]
        (recipe! dir recipe-name (str "(ns t.exit-" recipe-name " \"Exit.\")\n"
                                      "(defn -main [& _] (print \"a,b\\n\") (with-meta {:status " status "} {:cj/printed true}))")))
      (let [main (fn [recipe-name]
                   (let [status (atom nil)
                         err (java.io.StringWriter.)
                         out (with-redefs [skills/discover (fn [_ kind] (skills/winners (skills/all-entries kind [[:project (io/file dir)]])))
                                           cli/exit! (fn [s] (reset! status s))]
                               (binding [*err* err]
                                 (with-out-str (cli/-main "run" recipe-name))))]
                     {:status @status :out out :err (str err)}))]
        (doseq [[recipe-name reported] {"failed" ":status :failed" "cancelled" ":status :cancelled"
                                        "timed-out" ":status :timed-out" "interrupted" ":status :interrupted"
                                        "not-ok" ":ok? false"}]
          (let [{:keys [status out err]} (main recipe-name)]
            (is (= 1 status) recipe-name)
            (is (str/includes? out reported) "the result still prints before the failure exit")
            (is (= (str "cj: recipe reported " reported "\n") err) recipe-name)))
        (doseq [recipe-name ["done" "empty" "vector"]]
          (is (= {:status 0 :err ""} (select-keys (main recipe-name) [:status :err])) recipe-name))
        (testing "a result marked :cj/printed is not printed, and still sets the exit status"
          (is (= {:status 1 :out "a,b\n" :err "cj: recipe reported :status :interrupted\n"}
                 (main "printed-interrupted")))
          (is (= {:status 0 :out "a,b\n" :err ""} (main "printed-done"))))
        (let [{:keys [status err]} (main "throws")]
          (is (= 1 status))
          (is (str/starts-with? err "cj: boom\n") "an exception reports its message, not a result"))))))

(deftest documents-library-vars
  (let [ns-text (cli/doc-text (System/getProperty "user.dir") "clajent.git")
        var-text (cli/doc-text (System/getProperty "user.dir") "clajent.git/log")]
    (is (str/starts-with? ns-text "clajent.git\n\nGit as plain data"))
    (is (re-find #"(?m)^  status +Return branch" ns-text))
    (is (str/starts-with? var-text "clajent.git/log\n\n  (log cwd)\n  (log cwd options)\n\nReturn the last :n commits"))
    (is (= :not-found (:kind (error-data #(cli/doc-text "/" "no.such.namespace")))))
    (is (= :not-found (:kind (error-data #(cli/doc-text "/" "clajent.git/no-such-var")))))
    (testing "a namespace that exists but fails to load reports the load error"
      (let [data (error-data #(cli/doc-text "/" "clajent.cli-broken-fixture"))]
        (is (= :load-error (:kind data)))
        (is (= 'clajent.cli-broken-fixture (:namespace data)))))
    (testing "a referred clojure.core var is not documented as the namespace's own"
      (is (= :not-found (:kind (error-data #(cli/doc-text "/" "clajent.git/map"))))))
    (testing "ns.var finds ns/var when no namespace has the dotted name"
      (is (str/starts-with? (cli/doc-text "/" "clajent.claude.query!") "clajent.claude/query!"))
      (is (= :not-found (:kind (error-data #(cli/doc-text "/" "clajent.claude.no-such-var")))))
      (is (str/includes? (try (cli/doc-text "/" "no.such.thing") (catch Exception e (ex-message e)))
                         "no.such.thing")
          "when the fallback also fails, the error names what was asked for"))))
