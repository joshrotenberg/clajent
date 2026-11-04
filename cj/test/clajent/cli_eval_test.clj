(ns clajent.cli-eval-test
  (:require [clajent.cli :as cli]
            [clajent.cli-support :refer [in-dir]]
            [clajent.tools-test-support :refer [with-directory]]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest evaluates-forms-with-aliases
  (is (= 3 (cli/eval-forms "/tmp" "(def x 1) (+ x 2)")))
  (is (= "a-b" (cli/eval-forms "/tmp" "(str/join \"-\" [\"a\" \"b\"])")))
  (is (fn? (cli/eval-forms "/tmp" "git/status")))
  (testing "cwd is bound to the absolute directory"
    (is (= "/tmp/work" (cli/eval-forms "/tmp/work" "cwd")))
    (is (= (.getAbsolutePath (io/file "rel")) (cli/eval-forms "rel" "cwd")))))

(deftest eval-arity-errors-name-the-function
  (let [e (try (cli/eval-forms "/tmp" "(gh/pr-view 1301)") (catch Exception e e))]
    (is (= "clajent.gh/pr-view takes [pr options], got 1 argument" (ex-message e)))
    (is (= {:kind :invalid-input :hint "cj doc clajent.gh/pr-view"}
           (dissoc (ex-data e) :cause-message)))
    (is (re-find #"^Wrong number of args \(1\)" (:cause-message (ex-data e)))))
  (testing "nested calls and user-defined functions are named"
    (is (= "cj.user/f takes [a b], got 3 arguments"
           (ex-message (try (cli/eval-forms "/tmp" "(defn f [a b] a) (vector (f 1 2 3))")
                            (catch Exception e e))))))
  (testing "macro calls in the form are not named"
    (is (= "cj.user/f takes [a b], got 3 arguments"
           (ex-message (try (cli/eval-forms "/tmp" "(do (defn f [a b] a) (f 1 2 3))")
                            (catch Exception e e))))))
  (testing "the innermost call is named first, as it is evaluated first"
    (is (= "cj.user/g takes [a], got 2 arguments"
           (ex-message (try (cli/eval-forms "/tmp" "(defn f [a] a) (defn g [a] a) (f (g 1 2) 3)")
                            (catch Exception e e))))))
  (testing "of side-by-side calls, the first is named"
    (is (= "cj.user/f takes [a], got 2 arguments"
           (ex-message (try (cli/eval-forms "/tmp" "(defn f [a] a) (defn g [a] a) (do (f 1 2) (g 1 2))")
                            (catch Exception e e))))))
  (testing "arity errors from anonymous functions are unchanged"
    (is (re-find #"^Wrong number of args \(1\)"
                 (ex-message (try (cli/eval-forms "/tmp" "((fn [a b] a) 1)")
                                  (catch Exception e e))))))
  (testing "quoted lists are not calls"
    (is (re-find #"^Wrong number of args \(1\)"
                 (ex-message (try (cli/eval-forms "/tmp" "(do '(gh/pr-view 1) ((fn [a b] a) 1))")
                                  (catch Exception e e))))))
  (testing "arity errors from code called by the form pass through"
    (is (re-find #"^Wrong number of args \(1\)"
                 (ex-message (try (cli/eval-forms "/tmp" "(defn h [] ((fn [a b] a) 1)) (h)")
                                  (catch Exception e e))))))
  (testing "a misfit call in the form that did not run is still named"
    (let [e (try (cli/eval-forms "/tmp" "(do (when false (gh/pr-view 1)) ((fn [a b] a) 1))")
                 (catch Exception e e))]
      (is (= "clajent.gh/pr-view takes [pr options], got 1 argument" (ex-message e)))
      (is (re-find #"^Wrong number of args \(1\)" (:cause-message (ex-data e)))))))

(deftest eval-command-binds-the-run-directory
  (with-directory
    (fn [dir]
      (is (= (.getAbsolutePath (io/file dir))
             (edn/read-string (in-dir dir #(with-out-str (cli/dispatch ["eval" "cwd"])))))))))

(deftest eval-command-does-not-print-a-printed-result
  (is (= "a,b\n" (with-out-str (cli/dispatch ["eval" "(print \"a,b\\n\") (with-meta {:status :interrupted} {:cj/printed true})"])))
      "a value marked :cj/printed, as extract --csv returns, is not printed after the output")
  (is (= "{:status :interrupted}\n" (with-out-str (cli/dispatch ["eval" "{:status :interrupted}"])))))
