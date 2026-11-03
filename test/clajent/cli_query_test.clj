(ns clajent.cli-query-test
  (:require [clajent.cli :as cli]
            [clajent.cli-support :refer [cj! recipe!]]
            [clajent.cli.init :as init]
            [clajent.cli.query :as query]
            [clajent.cli.runs :as runs]
            [clajent.cli.skills :as skills]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def result
  "A recipe result shaped like a turn's, with what --raw keeps at two depths."
  {:status :completed :cost-usd 0.4M :budget {:limit 1M :spent 0.4M} :error nil
   :review {"findings" [{"summary" "Off by one" "file" "a.clj"} {"summary" "No test" "file" "b.clj"}]}
   :usage {:input-tokens 10} :settings-sources ["project"] :instructions ["/repo/AGENTS.md"]
   :native {:terminal {}}
   :context {:mode :hermetic :instructions [{:path "/repo/AGENTS.md" :bytes 10}]}
   :attempts [{:status :completed :usage {:input-tokens 10} :cost-usd 0.4M}]})

(defn- with-project
  "Call (f dir) with an empty user layer and durable runs under a temporary
  root; dir has a project recipe `result` that returns result and writes
  ran.txt, and a durable `stored` one."
  [f]
  (with-directory
    (fn [tmp]
      (let [dir (str tmp "/project")]
        (.mkdirs (io/file dir))
        (recipe! (str dir "/.cj") "result"
                 (str "(ns t.query-result \"Result.\")\n"
                      "(defn -main [& _] (spit (str (System/getProperty \"user.dir\") \"/ran.txt\") \"ran\") " (pr-str result) ")\n"))
        (recipe! (str dir "/.cj") "stored"
                 (str "(ns t.query-stored \"Stored.\" {:cj/durable true})\n"
                      "(defn -main [& _] " (pr-str result) ")\n"))
        (with-redefs [skills/config-dir (constantly (io/file tmp "user"))
                      runs/root (constantly (str tmp "/runs"))]
          (f dir))))))

(defn- edn-out [r] (edn/read-string (:out r)))

(deftest trim-drops-raw-keys-at-every-depth
  (is (= {:status :completed :cost-usd 0.4M :budget {:limit 1M :spent 0.4M} :error nil
          :review (:review result)
          :context {:mode :hermetic}
          :attempts [{:status :completed :cost-usd 0.4M}]}
         (query/trim result)))
  (is (= [1 "x" nil] (query/trim [1 "x" nil])))
  (testing "string keys are the recipe's own and stay"
    (is (= {"usage" 1} (query/trim {"usage" 1}))))
  (testing "a sorted map with string keys is left as it is"
    (let [m (sorted-map "b" 1 "a" {:usage 2 :n 3})]
      (is (= (sorted-map "a" {:n 3} "b" 1) (query/trim m)))
      (is (sorted? (query/trim m)))))
  (testing "an array-map of more than eight entries keeps its order, at any depth"
    (let [ks (mapv #(keyword (str "step-" %)) (range 12))
          steps (apply array-map (mapcat (fn [k] [k {:ok? true :usage {:n 1}}]) ks))
          trimmed (query/trim {:ok? true :steps steps :usage {} :runs [steps]})]
      (is (= ks (keys (:steps trimmed))))
      (is (= ks (keys (get-in trimmed [:runs 0]))))
      (is (= {:ok? true} (get-in trimmed [:steps :step-11])))
      (is (= [:ok? :steps :runs] (keys (query/trim (array-map :ok? true :usage {} :steps steps :runs [])))))))
  (testing "collections keep their type and metadata"
    (let [m (with-meta {:usage 1 :a [{:usage 2}]} {:cj/printed true})
          trimmed (query/trim m)]
      (is (= {:a [{}]} trimmed))
      (is (= {:cj/printed true} (meta trimmed)))
      (is (= {:x 1} (meta (query/trim (with-meta [{:usage 1}] {:x 1})))))
      (is (list? (query/trim (list {:usage 1}))))
      (is (= '({}) (query/trim (list {:usage 1}))))
      (is (seq? (query/trim (map identity [{:usage 1}]))))
      (is (= #{{}} (query/trim #{{:usage 1}})))
      (is (sorted? (query/trim (sorted-set 2 1)))))))

(deftest run-leaves-raw-keys-out-unless-raw
  (with-project
    (fn [dir]
      (let [r (cj! dir "run" "result")]
        (is (= 0 (:status r)))
        (is (= (query/trim result) (edn-out r)))
        (is (not (str/includes? (:out r) ":usage"))))
      (is (= result (edn-out (cj! dir "run" "result" "--raw"))) "--raw prints the whole result")
      (testing "cj resume of a stored result trims it the same way"
        (let [r (cj! dir "run" "stored")
              id (second (re-find #"(?m)^cj: durable run (\S+)$" (:err r)))]
          (is (= (query/trim result) (edn-out r)))
          (is (= (query/trim result) (edn-out (cj! dir "resume" id))))
          (is (= result (edn-out (cj! dir "resume" id "--raw"))))
          (is (= :hermetic (edn-out (cj! dir "resume" id "-q" "(get-in % [:context :mode])"))))
          (is (= :invalid-input (:kind (error-data #(cj! dir "resume" id "extra"))))))))))

(deftest run-applies-q-before-printing
  (with-project
    (fn [dir]
      (testing "-q prints EXPR of the result, with % bound to it and cj eval's aliases"
        (is (= ["a.clj" "b.clj"]
               (edn-out (cj! dir "run" "result" "-q" "(mapv #(get % \"file\") (get-in % [:review \"findings\"]))"))))
        (is (= "COMPLETED" (edn-out (cj! dir "run" "result" "-q" "(str/upper-case (name (:status %)))")))))
      (testing "-q sees what would print: the trimmed result, or the whole one with --raw"
        (is (nil? (edn-out (cj! dir "run" "result" "-q" "(:usage %)"))))
        (is (= {:input-tokens 10} (edn-out (cj! dir "run" "result" "--raw" "-q" "(:usage %)")))))
      (testing "an EXPR that does not read or compile fails before the recipe runs"
        (io/delete-file (io/file dir "ran.txt"))
        (doseq [expr ["(:status %" "(no-such-fn %)" "  "]]
          (let [data (error-data #(cj! dir "run" "result" "-q" expr))]
            (is (= :invalid-input (:kind data)) expr)
            (is (= expr (:expr data)) expr))
          (is (not (.exists (io/file dir "ran.txt"))) expr))
        (is (= :invalid-input (:kind (error-data #(cj! dir "run" "result" "-q")))) "-q needs a value")
        (is (= :invalid-input (:kind (error-data #(cj! dir "run" "result" "-q" "%" "-q" "%"))))))
      (testing "-q filters the recipe listing, with or without --all"
        (let [names (edn-out (cj! dir "run" "-q" "(mapv :name %)"))]
          (is (every? string? names))
          (is (some #{"result"} names))
          (is (some #{"stored"} names)))
        (let [listed (edn-out (cj! dir "run" "--all" "-q" "(mapv (juxt :name :layer) (filter #(= :project (:layer %)) %))"))]
          (is (= #{["result" :project] ["stored" :project]} (set listed))))
        (is (= (edn-out (cj! dir "run")) (edn-out (cj! dir "run" "--raw"))) "--raw leaves a listing as it is")
        (is (= :invalid-input (:kind (error-data #(cj! dir "run" "-q" "(:name %"))))))
      (testing "an EXPR that fails on the result reports it, prints the whole result and exits 1"
        (let [r (cj! dir "run" "result" "-q" "(inc %)")]
          (is (= 1 (:status r)))
          (is (str/starts-with? (:err r) "cj: EXPR \"(inc %)\" failed: "))
          (is (str/includes? (:err r) "; printing the whole result"))
          (is (= (query/trim result) (edn-out r)))
          (is (.exists (io/file dir "ran.txt"))))))))

(deftest doctor-and-config-take-q
  (with-directory
    (fn [dir]
      (with-redefs [init/doctor (fn [_] {:tools {:bb true} :warnings []})
                    cli/config-command (fn [_ args] {:args args :tiers {:default {:provider :claude}}})]
        (is (= {:bb true} (edn-out (cj! dir "doctor" "-q" "(:tools %)"))))
        (is (= {:tools {:bb true} :warnings []} (edn-out (cj! dir "doctor"))))
        (is (= :claude (edn-out (cj! dir "config" "-q" "(get-in % [:tiers :default :provider])"))))
        (is (= ["--origin"] (edn-out (cj! dir "config" "--origin" "-q" "(:args %)")))
            "the other arguments still reach cj config")
        (is (= :invalid-input (:kind (error-data #(cj! dir "doctor" "-q" "(:tools")))))))))

(deftest edn-reads-stdin-or-a-file
  (with-directory
    (fn [dir]
      (let [text (pr-str result)
            stdin (fn [& args] (:out (with-in-str text (apply cj! dir "edn" args))))]
        (write! dir "result.edn" text)
        (testing "from stdin"
          (is (= "Off by one\n" (stdin "(get-in % [:review \"findings\" 0 \"summary\"])" "--lines")))
          (is (= (:review result) (edn/read-string (stdin "(:review %)"))))
          (is (= (:review result) (edn/read-string (stdin "(:review %)" "-"))) "- names stdin"))
        (testing "from a file, relative to the directory cj runs in or absolute"
          (is (= :completed (edn-out (cj! dir "edn" "(:status %)" "result.edn"))))
          (is (= :completed (edn-out (cj! dir "edn" "(:status %)" (str dir "/result.edn"))))))
        (testing "only the first value is read, and unknown tags read as tagged literals"
          (write! dir "two.edn" "{:a #object[java.io.File \"x\"]} {:b 2}")
          (is (= "#object [java.io.File \"x\"]\n" (:out (cj! dir "edn" "(:a %)" "two.edn" "--lines")))))
        (testing "cwd and the aliases are there, and more than one form runs in order"
          (is (= dir (edn-out (cj! dir "edn" "cwd" "result.edn"))))
          (is (= 2 (edn-out (cj! dir "edn" "(def n (count (get-in % [:review \"findings\"]))) n" "result.edn")))))
        (testing "nil prints as nil"
          (is (= "nil\n" (:out (cj! dir "edn" "(:missing %)" "result.edn")))))))))

(deftest edn-output-formats
  (with-directory
    (fn [dir]
      (write! dir "rows.edn" (pr-str {:rows [{:name "a" :n 1} {:name "bb" :tags #{:x} :note "two\nlines"}]
                                      :kw :ns/kw :s "text"}))
      (let [out (fn [& args] (:out (apply cj! dir "edn" args)))]
        (testing "--json: keywords as their names with namespaces, sets as arrays"
          (is (= {"rows" [{"name" "a" "n" 1} {"name" "bb" "tags" ["x"] "note" "two\nlines"}]
                  "kw" "ns/kw" "s" "text"}
                 (json/read-str (out "%" "rows.edn" "--json"))))
          (is (= 1 (count (str/split-lines (out "%" "rows.edn" "--json")))) "one line"))
        (testing "--lines: one item per line, strings as they are"
          (is (= "a\nbb\n" (out "(map :name (:rows %))" "rows.edn" "--lines")))
          (is (= "text\n" (out "(:s %)" "rows.edn" "--lines")))
          (is (= ":ns/kw\n" (out "(:kw %)" "rows.edn" "--lines")))
          (is (= "" (out "(:missing %)" "rows.edn" "--lines"))))
        (testing "--table: aligned columns in the order keys first appear"
          (is (= (str "name  n  tags   note\n"
                      "a     1\n"
                      "bb       #{:x}  two lines\n")
                 (out "(:rows %)" "rows.edn" "--table")))
          (is (= "name  n\na     1\n" (out "(first (:rows %))" "rows.edn" "--table")) "a map is one row")
          (is (= "" (out "[]" "rows.edn" "--table")))
          (is (= :invalid-input (:kind (error-data #(out "(:s %)" "rows.edn" "--table"))))
              "--table takes maps"))))))

(deftest edn-reports-bad-input-as-invalid-input
  (with-directory
    (fn [dir]
      (write! dir "v.edn" "{:a 1}")
      (write! dir "bad.edn" "{:a")
      (write! dir "empty.edn" "  \n")
      (doseq [[args why] [[["(:a %" "v.edn"] "an EXPR that does not read"]
                          [["(no-such-fn %)" "v.edn"] "an EXPR that does not compile"]
                          [["(inc %)" "v.edn"] "an EXPR that fails on the value"]
                          [["" "v.edn"] "an empty EXPR"]
                          [[] "no EXPR"]
                          [["%" "bad.edn"] "a file that is not EDN"]
                          [["%" "empty.edn"] "a file with no value"]
                          [["%" "missing.edn"] "a file that does not exist"]
                          [["%" "v.edn" "extra"] "an extra argument"]
                          [["%" "v.edn" "--json" "--lines"] "two formats"]
                          [["%" "v.edn" "--yaml"] "an unknown option"]]]
        (is (= :invalid-input (:kind (error-data #(apply cj! dir "edn" args)))) why))
      (let [data (error-data #(cj! dir "edn" "(inc %)" "v.edn"))]
        (is (= "(inc %)" (:expr data)) "the error names the EXPR"))
      (is (str/includes? (:out (cj! dir "edn" "--help")) "cj edn EXPR [FILE]")))))
