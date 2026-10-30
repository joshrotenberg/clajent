(ns clajent.extract-test
  (:require [clajent.cli.config :as config]
            [clajent.cli.recipes :as recipes]
            [clajent.cli.skills :as skills]
            [clajent.core]
            [clajent.tools-test-support :refer [with-directory error-data write!]]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- load! []
  (recipes/load-recipe! (str (skills/source-root) "/recipes/extract.clj")))

(defn- var-of [sym] @(ns-resolve 'cj.recipes.extract sym))

(defn- attrs [] (skills/ns-attrs (skills/ns-form (io/file (skills/source-root) "recipes" "extract.clj"))))

(defn- args [argv] (recipes/parse-args (:cj/args (attrs)) argv))

(defn- in-dir [dir f]
  (let [user-dir (System/getProperty "user.dir")]
    (try (System/setProperty "user.dir" dir) (f)
         (finally (System/setProperty "user.dir" user-dir)))))

(def ^:private contact-json
  "{\"type\": \"object\",
    \"required\": [\"name\"],
    \"properties\": {\"name\": {\"type\": \"string\"},
                     \"email\": {\"type\": \"string\"},
                     \"age\": {\"type\": \"integer\"}}}")

(deftest arguments
  (load!)
  (is (= {:file ["a.txt" "b.txt"] :schema "s.json" :concurrency 2} (args ["a.txt" "b.txt" "--schema" "s.json"])))
  (is (= {:file ["a.txt"] :schema "s.edn" :csv true :concurrency 4}
         (args ["a.txt" "--schema" "s.edn" "--csv" "--concurrency" "4"])))
  (is (= :invalid-input (:kind (error-data #(args ["a.txt"])))) "--schema is required")
  (is (= :invalid-input (:kind (error-data #(args ["--schema" "s.json"])))) "a file is required")
  (is (= :default (:cj/tier (attrs)))))

(deftest schema-is-read-as-json-or-edn
  (load!)
  (with-directory
    (fn [dir]
      (let [read-schema (var-of 'read-schema)]
        (write! dir "contact.json" contact-json)
        (write! dir "contact.edn" "{:type :object :required [:name] :properties {:name {:type :string} :kind {:enum [:a :b]}}}")
        (is (= ["name" "email" "age"] (keys (get (read-schema dir "contact.json") "properties"))))
        (is (= {"type" "object" "required" ["name"]
                "properties" {"name" {"type" "string"} "kind" {"enum" ["a" "b"]}}}
               (read-schema dir "contact.edn"))
            "EDN keywords are read as strings")
        (is (= "object" (get (read-schema "/" (str dir "/contact.json")) "type")) "an absolute path")
        (testing "anything but an object schema with properties is :invalid-input"
          (write! dir "array.json" "{\"type\": \"array\", \"items\": {\"type\": \"string\"}}")
          (write! dir "empty.edn" "{:type :object :properties {}}")
          (write! dir "broken.json" "{\"type\": ")
          (doseq [path ["missing.json" "array.json" "empty.edn" "broken.json"]]
            (is (= {:kind :invalid-input :argument :schema :file path}
                   (error-data #(read-schema dir path)))
                path)))))))

(deftest strict-schema-is-what-codex-requires
  (load!)
  (let [strict (var-of 'strict)
        schema (strict {"type" "object"
                        "required" ["total" "name" "nope"]
                        "properties" {"name" {"type" "string"}
                                      "total" {"type" "number"}
                                      "note" {"type" ["string" "null"]}
                                      "kind" {"type" "string" "enum" ["a" "b"]}
                                      "lines" {"type" "array"
                                               "items" {"type" "object"
                                                        "additionalProperties" true
                                                        "properties" {"sku" {"type" "string"}}}}
                                      "payer" {"anyOf" [{"$ref" "#/$defs/party"}]}}
                        "$defs" {"party" {"type" "object" "properties" {"id" {"type" "integer"}}}}})]
    (is (false? (get schema "additionalProperties")))
    (is (= ["total" "name" "note" "kind" "lines" "payer"] (get schema "required"))
        "the schema's required first, in its order, then every other property; unknown names dropped")
    (is (= {"type" "string"} (get-in schema ["properties" "name"])) "a required property is unchanged")
    (is (= ["string" "null"] (get-in schema ["properties" "note" "type"])) "null is not added twice")
    (is (= {"type" ["string" "null"] "enum" ["a" "b" nil]} (get-in schema ["properties" "kind"])))
    (is (= ["array" "null"] (get-in schema ["properties" "lines" "type"])))
    (let [item (get-in schema ["properties" "lines" "items"])]
      (is (false? (get item "additionalProperties")) "nested objects are strict too, overriding true")
      (is (= ["sku"] (get item "required")))
      (is (= ["string" "null"] (get-in item ["properties" "sku" "type"]))))
    (is (= [{"$ref" "#/$defs/party"} {"type" "null"}] (get-in schema ["properties" "payer" "anyOf"])))
    (is (= {"type" "object" "additionalProperties" false "required" ["id"]
            "properties" {"id" {"type" ["integer" "null"]}}}
           (get-in schema ["$defs" "party"])))
    (is (= schema (strict schema)) "strict is idempotent")))

(deftest problems-check-data-against-the-schema
  (load!)
  (let [problems (var-of 'problems)
        schema ((var-of 'strict) {"type" "object"
                                  "required" ["name" "age" "tags"]
                                  "properties" {"name" {"type" "string"}
                                                "age" {"type" "integer"}
                                                "tags" {"type" "array" "items" {"type" "string"}}
                                                "kind" {"enum" ["a" "b"]}
                                                "who" {"anyOf" [{"type" "string"} {"type" "integer"}]}}})]
    (is (nil? (problems schema {"name" "Ann" "age" 3 "tags" ["x"] "kind" nil "who" 7})))
    (is (nil? (problems schema {"name" "Ann" "age" 3.0M "tags" [] "kind" "a" "who" nil}))
        "a whole decimal is an integer")
    (is (= [{:path ["kind"] :problem "missing"}
            {:path ["who"] :problem "missing"}
            {:path ["extra"] :problem "not in the schema"}
            {:path ["name"] :problem "expected string"}
            {:path ["age"] :problem "expected integer"}
            {:path ["tags" 1] :problem "expected string"}]
           (problems schema {"name" 1 "age" 2.5 "tags" ["x" 2] "extra" true})))
    (is (= [{:path ["kind"] :problem "expected one of [\"a\" \"b\" nil]"}
            {:path ["who"] :problem "matches none of anyOf"}]
           (problems schema {"name" "n" "age" 1 "tags" [] "kind" "c" "who" true})))
    (is (= [{:path [] :problem "expected object"}] (problems schema "text")))
    (is (= (var-of 'max-problems)
           (count (problems schema {"name" "n" "age" 1 "tags" (vec (range 50)) "kind" nil "who" nil})))
        "problems are capped")))

(deftest csv-has-a-row-per-file-and-a-column-per-property
  (load!)
  (let [csv (var-of 'csv)
        schema ((var-of 'strict) {"type" "object" "required" ["total" "name"]
                                  "properties" {"name" {"type" "string"} "total" {"type" "number"}
                                                "lines" {"type" "array"}}})]
    (is (= (str "file,status,total,name,lines\n"
                "a.txt,accepted,12.5,\"Ann \"\"A\"\", Jr.\",\"[{\"\"sku\"\":\"\"x\"\"}]\"\n"
                "b.txt,accepted,1,,\n"
                "c.txt,rejected,,,\n"
                "d.txt,too-large,,,\n")
           (csv schema [{:file "a.txt" :status :accepted
                         :data {"name" "Ann \"A\", Jr." "total" 12.5M "lines" [{"sku" "x"}]}}
                        {:file "b.txt" :status :accepted :data {"name" nil "total" 1 "lines" nil}}
                        {:file "c.txt" :status :rejected :data {"name" "kept out" "total" "x" "lines" nil}}
                        {:file "d.txt" :status :too-large :bytes 1 :limit 0}])))))

(defn- prompt-file [prompt] (second (re-find #"Document: (\S+)" prompt)))

(defn- data-for [file]
  {"name" (str "Name " file) "email" nil "age" 30})

(deftest main-fans-out-one-checked-turn-per-file
  (load!)
  (with-directory
    (fn [dir]
      (let [main (var-of '-main)
            requests (atom [])
            reply (fn [request] {:status :completed :data (data-for (prompt-file (:prompt request))) :cost-usd 0.25M})
            run (fn [opts & {:keys [turn] :or {turn reply}}]
                  (reset! requests [])
                  (with-redefs [config/user-file (constantly (io/file dir "missing.edn"))
                                clajent.core/run! (fn [request & _]
                                                    (swap! requests conj request)
                                                    (turn request))]
                    (in-dir dir #(main (merge {:schema "contact.json" :concurrency 2 :tier :default} opts)))))]
        (write! dir "contact.json" contact-json)
        (doseq [f ["a.txt" "b.txt" "c.txt"]] (write! dir f (str "Text of " f)))
        (write! dir "notes/d.txt" "Text of d")
        (write! dir "big.txt" (apply str (repeat (inc (var-of 'max-bytes)) "x")))
        (testing "Claude: one tool-less turn per file with the strict schema and the deny-writes hook"
          (let [result (run {:file ["a.txt" "notes/d.txt"] :provider :claude})
                request (first (filter #(= "a.txt" (prompt-file (:prompt %))) @requests))
                options (:provider-options request)]
            (is (= 2 (count @requests)))
            (is (= dir (:cwd request)))
            (is (= [] (:tools options)))
            (is (= "dontAsk" (:permission-mode options)))
            (is (str/includes? (pr-str (:settings options)) "deny-writes"))
            (is (= ((var-of 'strict) (json/read-str contact-json)) (:output-schema request) (:schema result)))
            (is (= {:work-id :extract/fields} (:metadata request)) "the request comes from the work contract")
            (is (str/includes? (:prompt request) "<document>\nText of a.txt\n</document>"))
            (is (str/includes? (:prompt request) "do not read other files or modify anything"))
            (is (= {:mode :hermetic :env-passthrough config/cj-env} (:context request)))
            (is (= [{:file "a.txt" :status :accepted :data (data-for "a.txt") :provider :claude
                     :hooks :attached :denied {:count 0 :last nil} :cost-usd 0.25M}
                    {:file "notes/d.txt" :status :accepted :data (data-for "notes/d.txt") :provider :claude
                     :hooks :attached :denied {:count 0 :last nil} :cost-usd 0.25M}]
                   (:results result)))
            (is (= 0.5M (:cost-usd result)))
            (is (= [] (:warnings result)))))
        (testing "Codex gets the read-only sandbox"
          (let [result (run {:file ["a.txt"] :provider :codex})
                options (:provider-options (first @requests))]
            (is (= "read-only" (:sandbox options)))
            (is (= "never" (:approval-policy options)))
            (is (true? (:skip-git-repo-check options)))
            (is (empty? (select-keys options [:tools :permission-mode :max-turns])))
            (is (= :unsupported (get-in result [:results 0 :hooks])))))
        (testing "results keep file order when turns finish out of order"
          (let [b-started (promise)
                overlapped (atom nil)
                result (run {:file ["a.txt" "b.txt" "c.txt"] :provider :claude}
                            :turn (fn [request]
                                    (case (prompt-file (:prompt request))
                                      "a.txt" (reset! overlapped (deref b-started 10000 false))
                                      "b.txt" (deliver b-started true)
                                      nil)
                                    (reply request)))]
            (is (true? @overlapped) "b's turn runs while a's waits")
            (is (= ["a.txt" "b.txt" "c.txt"] (mapv :file (:results result))))
            (is (every? #(= :accepted (:status %)) (:results result)))))
        (testing "a file over max-bytes is reported, not cut, and gets no turn"
          (let [result (run {:file ["big.txt" "a.txt"] :provider :claude})]
            (is (= ["a.txt"] (mapv (comp prompt-file :prompt) @requests)))
            (is (= {:file "big.txt" :status :too-large :bytes (inc (var-of 'max-bytes)) :limit (var-of 'max-bytes)}
                   (first (:results result))))
            (is (= [(str "big.txt: not read, " (inc (var-of 'max-bytes)) " bytes is over the limit of " (var-of 'max-bytes))]
                   (:warnings result)))))
        (testing "data that does not match, no data, a failed turn and a thrown turn are reported per file"
          (let [result (run {:file ["a.txt" "b.txt" "c.txt" "notes/d.txt"] :provider :claude :concurrency 1}
                            :turn (fn [request]
                                    (case (prompt-file (:prompt request))
                                      "a.txt" {:status :completed :data {"name" 7 "email" nil "age" 1 "x" 1} :cost-usd 0.1M}
                                      "b.txt" {:status :completed :text "no json" :cost-usd 0.1M}
                                      "c.txt" {:status :failed :text "partial" :error {:kind :timeout}}
                                      (throw (ex-info "boom" {:kind :invalid-request})))))
                [a b c d] (:results result)]
            (is (= :rejected (:status a)))
            (is (= {"name" 7 "email" nil "age" 1 "x" 1} (:data a)) "the data that did not match is kept")
            (is (= [{:path ["x"] :problem "not in the schema"} {:path ["name"] :problem "expected string"}]
                   (:problems a)))
            (is (= :rejected (:status b)))
            (is (= {:reason :missing-structured-output} (:problems b)))
            (is (= "no json" (:text b)))
            (is (= {:status :failed :text "partial" :error {:kind :timeout}}
                   (select-keys c [:status :text :error :data])))
            (is (= {:file "notes/d.txt" :status :failed :provider :claude
                    :error {:class "clojure.lang.ExceptionInfo" :message "boom" :data {:kind :invalid-request}}}
                   d))
            (is (= 0.2M (:cost-usd result)))
            (is (= ["a.txt: rejected, [{:path [\"x\"], :problem \"not in the schema\"} {:path [\"name\"], :problem \"expected string\"}]"
                    "b.txt: rejected, {:reason :missing-structured-output}"
                    "c.txt: the turn failed (timeout)"
                    "notes/d.txt: the turn threw clojure.lang.ExceptionInfo: boom"]
                   (:warnings result)))))
        (testing "a spent budget starts no further turn"
          (let [result (run {:file ["a.txt" "b.txt"] :provider :claude :concurrency 1 :budget-usd 0.25})]
            (is (= 1 (count @requests)))
            (is (= 0.25M (:max-budget-usd (:provider-options (first @requests)))))
            (is (= :budget (get-in result [:results 1 :error :kind])))
            (is (= ["b.txt: not run, the budget was spent"] (:warnings result)))
            (is (= {:limit 0.25M :spent 0.25M} (:budget result)))))
        (testing "--csv prints CSV and returns nil"
          (let [out (with-out-str (is (nil? (run {:file ["a.txt" "big.txt"] :provider :claude :csv true}))))]
            (is (= "file,status,name,email,age\na.txt,accepted,Name a.txt,,30\nbig.txt,too-large,,,\n" out))))
        (testing "bad arguments fail before any turn"
          (doseq [opts [{:file ["a.txt" "missing.txt"]}
                        {:file ["a.txt"] :schema "missing.json"}
                        {:file ["a.txt"] :concurrency 0}
                        {:file ["a.txt"] :concurrency 257}]]
            (is (= :invalid-input (:kind (error-data #(run (assoc opts :provider :claude))))) (pr-str opts))
            (is (empty? @requests) (pr-str opts))))))))
