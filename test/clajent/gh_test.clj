(ns clajent.gh-test
  "Babagent behavior ported to explicit library inputs and synthetic gh."
  (:require [clajent.gh :as gh]
            [clajent.tools-test-support :refer [with-gh error-data]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest combines-pages
  (is (= [1 2 3] (gh/combine-pages [[1 2] [3]])))
  (is (= {"total_count" 3 "items" [1 2 3]}
         (gh/combine-pages [{"total_count" 3 "items" [1 2]} {"total_count" 3 "items" [3]}])))
  (is (= {"data" {"nodes" [{"n" 1} {"n" 2}] "pageInfo" {"hasNextPage" false}}}
         (gh/combine-pages [{"data" {"nodes" [{"n" 1}] "pageInfo" {"hasNextPage" true}}}
                            {"data" {"nodes" [{"n" 2}] "pageInfo" {"hasNextPage" false}}}])))
  (is (= {"a" 1} (gh/combine-pages [{"a" 1}])))
  (is (nil? (gh/combine-pages []))))

(deftest parses-exact-json-keys-and-one-document
  (is (= {"headRefName" "x" "a b" 1 "path/to" 2 "λ" false}
         (gh/parse "{\"headRefName\":\"x\",\"a b\":1,\"path/to\":2,\"λ\":false}")))
  (is (nil? (gh/parse " \n")))
  (is (false? (gh/parse "false")))
  (is (thrown? Exception (gh/parse "{} []"))))

(deftest api-combines-pages-with-explicit-cwd-and-environment
  (with-gh {:out "[[{\"id\":1}],[{\"id\":2}]]"}
    (fn [execution invocation]
      (is (= [{"id" 1} {"id" 2}]
             (gh/api "repos/{owner}/{repo}/issues"
                     (merge execution {:method "GET" :fields ["per_page=50"]
                                       :raw-fields ["state=open"] :paginate true :repo "o/r"}))))
      (is (= ["api" "repos/{owner}/{repo}/issues" "--method" "GET" "-F" "per_page=50"
              "-f" "state=open" "--paginate" "--slurp"]
             (get (invocation) "argv")))
      (is (= "o/r" (get (invocation) "repo")))
      (is (= (:cwd execution) (get (invocation) "cwd")))
      (is (true? (get (invocation) "path_present"))))))

(deftest malformed-slurped-output-is-an-output-error-after-launch
  (doseq [out ["" "{}"]]
    (with-gh {:out out :exit 0}
      (fn [execution invocation]
        (let [error (error-data #(gh/api "repos/o/r/issues"
                                       (assoc execution :method "GET" :paginate true)))]
          (is (some? (invocation)))
          (is (= :invalid-command-output (:kind error)))
          (is (= out (:stdout error)))
          (is (= (:cwd execution) (:cwd error)))
          (is (= 0 (:exit error))))))))

(deftest lists-and-views
  (with-gh {:out "[{\"number\":7}]"}
    (fn [execution invocation]
      (is (= [{"number" 7}]
             (gh/pr-list (merge execution {:repo "o/r" :state "all" :limit 5 :labels ["bug" "ui"]}))))
      (is (= ["pr" "list" "--repo" "o/r" "--state" "all" "--limit" "5"
              "--label" "bug" "--label" "ui" "--json" (str/join "," gh/pr-list-fields)]
             (get (invocation) "argv")))
      (gh/pr-list (merge execution {:head "issue-7-fix" :state "merged" :fields ["number"]}))
      (is (= ["pr" "list" "--head" "issue-7-fix" "--state" "merged" "--json" "number"]
             (get (invocation) "argv")))
      (is (= :invalid-input (:kind (error-data #(gh/pr-list (assoc execution :head "--web"))))))
      (is (= :invalid-input (:kind (error-data #(gh/issue-list (assoc execution :head "b")))))
          "issue lists take no :head")))
  (with-gh {:out "{}"}
    (fn [execution invocation]
      (gh/pr-view nil (assoc execution :fields [:number :title]))
      (is (= ["pr" "view" "--json" "number,title"] (get (invocation) "argv")))
      (gh/issue-view 12 (assoc execution :repo "o/r"))
      (is (= ["issue" "view" "12" "--repo" "o/r" "--json" (str/join "," gh/issue-view-fields)]
             (get (invocation) "argv")))
      (gh/issue-list execution)
      (is (= ["issue" "list" "--json" (str/join "," gh/issue-list-fields)]
             (get (invocation) "argv"))))))

(deftest checks-preserve-native-outcomes-and-distinguish-errors
  (with-gh {:out "[{\"name\":\"test\",\"bucket\":\"pass\"},{\"name\":\"lint\",\"bucket\":\"pending\"}]" :exit 8}
    (fn [execution _]
      (let [result (gh/pr-checks 3 execution)]
        (is (= :pending (:state result)))
        (is (= 8 (:exit result)))
        (is (= {:pass 1 :fail 0 :pending 1 :skipping 0 :cancel 0} (:counts result)))
        (is (= ["test" "lint"] (mapv #(get % "name") (:checks result)))))))
  (with-gh {:out "[{\"bucket\":\"fail\"}]" :exit 1}
    (fn [execution _] (is (= :fail (:state (gh/pr-checks 3 execution))))))
  (with-gh {:err "no checks reported on the 'x' branch\n" :exit 1}
    (fn [execution _]
      (is (= {:counts {:pass 0 :fail 0 :pending 0 :skipping 0 :cancel 0} :state :none :checks []
              :exit 1 :stderr "no checks reported on the 'x' branch\n"}
             (gh/pr-checks nil execution)))))
  (with-gh {:err "authentication required\n" :exit 1}
    (fn [execution _]
      (is (= :command-failed (:kind (error-data #(gh/pr-checks 3 execution)))))))
  (with-gh {:out "{\"message\":\"Not Found\"}" :exit 1}
    (fn [execution _]
      (let [error (error-data #(gh/pr-checks 3 execution))]
        (is (= :command-failed (:kind error)))
        (is (= (.getCanonicalPath (io/file (:cwd execution))) (:cwd error)))
        (is (= {"message" "Not Found"} (:body error))))))
  (is (= :fail (:state (gh/summarize-checks [{"bucket" "pass"} {"bucket" "cancel"}]))))
  (is (= :unknown (:state (gh/summarize-checks [{"bucket" "future-state"}])))))

(deftest json-checks-use-their-buckets-even-with-successful-native-exits
  (doseq [[bucket expected] [["pending" :pending] ["fail" :fail]]]
    (with-gh {:out (str "[{\"bucket\":\"" bucket "\"}]") :exit 0}
      (fn [execution _]
        (let [result (gh/pr-checks 3 execution)]
          (is (= expected (:state result)))
          (is (= 0 (:exit result)))))))
  (is (= :pass (:state (gh/summarize-checks [{"bucket" "skipping"}])))))

(deftest errors-carry-native-message-body-and-exit
  (with-gh {:out "{\"message\":\"Not Found\",\"status\":\"404\"}"
            :err "gh: Not Found (HTTP 404)\n" :exit 1}
    (fn [execution _]
      (let [error (error-data #(gh/api "repos/nope/nope" execution))]
        (is (= :command-failed (:kind error)))
        (is (= 1 (:exit error)))
        (is (= {"message" "Not Found" "status" "404"} (:body error)))
        (is (str/includes? (:stderr error) "HTTP 404"))
        (is (not (contains? error :babashka/exit)))))))

(deftest fields-take-text-or-names
  (doseq [fields ["number,title" "number, title," ["number" "title"] [:number :title]]]
    (is (= ["number" "title"] (gh/field-names fields))))
  (is (= [] (gh/field-names ""))))

(deftest arguments-and-environment-are-literal
  (with-gh {:out "{}"}
    (fn [execution invocation]
      (let [literal "value=$(touch marker);\nwith a newline"]
        (gh/api "repos/o/r/issues" (-> execution
                                       (assoc :raw-fields [(str "body=" literal)])
                                       (assoc-in [:env "CLAJENT_GH_EXTRA"] literal)))
        (is (= ["api" "repos/o/r/issues" "-f" (str "body=" literal)] (get (invocation) "argv")))
        (is (= literal (get (invocation) "extra")))
        (is (not (.exists (io/file (:cwd execution) "marker"))))))))

(deftest rejects-application-options-and-ambiguous-operands-before-launch
  (with-gh {:out "{}"}
    (fn [execution invocation]
      (doseq [f [#(gh/api "repos/o/r" (dissoc execution :cwd))
                 #(gh/api "repos/o/r" (assoc execution :cwd "."))
                 #(gh/api "--help" execution)
                 #(gh/pr-view "--web" execution)
                 #(gh/issue-view nil execution)
                 #(gh/pr-list (assoc execution :task :bba))
                 #(gh/pr-list (assoc execution :limit 0))
                 #(gh/api "repos/o/r" (assoc execution :repo "o/r" :env false))
                 #(gh/api "repos/o/r" (assoc execution :env {"X" nil}))]]
        (is (= :invalid-input (:kind (error-data f)))))
      (is (nil? (invocation))))))

(deftest missing-cwd-is-reported-as-required
  (with-gh {:out "[]"}
    (fn [execution invocation]
      (doseq [f [#(gh/pr-list (dissoc execution :cwd))
                 #(gh/pr-view 1 (dissoc execution :cwd))
                 #(gh/issue-list (dissoc execution :cwd))
                 #(gh/issue-view 1 (dissoc execution :cwd))
                 #(gh/pr-checks 1 (dissoc execution :cwd))
                 #(gh/api "repos/o/r" (dissoc execution :cwd))]]
        (let [error (try (f) nil (catch clojure.lang.ExceptionInfo e e))]
          (is (= ":cwd is required: an absolute directory" (ex-message error)))
          (is (= {:argument :cwd :kind :invalid-input} (ex-data error)))))
      (is (nil? (invocation))))))
