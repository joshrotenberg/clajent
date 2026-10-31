(ns clajent.ask-test
  (:require [clajent.cli.config :as config]
            [clajent.cli.recipes :as recipes]
            [clajent.cli.skills :as skills]
            [clajent.core]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- load! []
  (recipes/load-recipe! (str (skills/source-root) "/recipes/ask.clj")))

(defn- var-of [sym] @(ns-resolve 'cj.recipes.ask sym))

(defn- args [argv]
  (recipes/parse-args (:cj/args (skills/ns-attrs (skills/ns-form (io/file (skills/source-root) "recipes" "ask.clj"))))
                      argv))

(defn- in-dir [dir f]
  (let [user-dir (System/getProperty "user.dir")]
    (try (System/setProperty "user.dir" dir) (f)
         (finally (System/setProperty "user.dir" user-dir)))))

(def ^:private answer
  {"answer" "In parse-args." "sources" [{"path" "src/a.clj" "line" 3 "quote" "(defn parse-args"}]
   "confidence" "high"})

(deftest arguments
  (load!)
  (is (= {:question ["where" "is" "x"]} (args ["where" "is" "x"])))
  (is (= {:question ["why"] :dir "sub"} (args ["why" "--dir" "sub"])))
  (is (= :invalid-input (:kind (error-data #(args []))))))

(deftest schema-asks-for-answer-sources-and-confidence
  (load!)
  (let [schema (var-of 'schema)
        source (get-in schema ["properties" "sources" "items"])]
    (is (= ["answer" "sources" "confidence"] (get schema "required")))
    (is (= (set (get schema "required")) (set (keys (get schema "properties")))))
    (is (false? (get schema "additionalProperties")))
    (is (= ["path" "line" "quote"] (get source "required")))
    (is (= (set (get source "required")) (set (keys (get source "properties")))))
    (is (false? (get source "additionalProperties")))
    (is (= "integer" (get-in source ["properties" "line" "type"])))))

(deftest prompt-has-the-question
  (load!)
  (let [text ((var-of 'prompt) "where is x")]
    (is (str/ends-with? text "Question: where is x"))
    (is (str/includes? text "do not modify anything"))))

(deftest main-runs-one-read-only-turn
  (load!)
  (with-directory
    (fn [dir]
      (let [main (var-of '-main)
            requests (atom [])
            sub (io/file dir "sub")
            run (fn [opts]
                  (reset! requests [])
                  (with-redefs [config/user-file (constantly (io/file dir "missing.edn"))
                                clajent.core/run! (fn [request & _]
                                                    (swap! requests conj request)
                                                    {:status :completed :data answer :cost-usd 0.1M
                                                     :context {:mode :hermetic}})]
                    (in-dir dir #(main (merge {:question ["where" "is" "x"] :tier :default} opts)))))]
        (.mkdirs sub)
        (testing "Claude gets read-only tools, the deny-writes hook, the cwd and the schema"
          (let [result (run {:provider :claude})
                request (first @requests)
                options (:provider-options request)]
            (is (= 1 (count @requests)))
            (is (= (.getCanonicalPath (io/file dir)) (:cwd request)))
            (is (= ["Read" "Grep" "Glob"] (:tools options)))
            (is (= "dontAsk" (:permission-mode options)))
            (is (not (contains? options :allowed-tools)))
            (is (true? (:strict-mcp-config options)) "no MCP servers, even with --ambient")
            (is (str/includes? (pr-str (:settings options)) "deny-writes"))
            (is (= {:mode :hermetic :capabilities #{:read}} (:context result)) "the result says what the turn could do")
            (is (= {:mode :hermetic :env-passthrough config/cj-env} (:context request)) "no instruction files in dir")
            (is (not (contains? options :setting-sources)))
            (is (= (var-of 'schema) (:output-schema request)))
            (is (str/ends-with? (:prompt request) "Question: where is x"))
            (is (= :attached (:hooks result)))
            (is (= {:count 0 :last nil} (:denied result)))
            (is (= answer (:answer result)))
            (is (= "where is x" (:question result)))))
        (testing "Codex gets the read-only sandbox"
          (let [result (run {:provider :codex})
                options (:provider-options (first @requests))]
            (is (= "read-only" (:sandbox options)))
            (is (= "never" (:approval-policy options)))
            (is (not (contains? options :ignore-user-config)))
            (is (true? (:skip-git-repo-check options)))
            (is (= "disabled" (:web-search options)))
            (is (= ["apps" "multi_agent"] (:disabled-features options)) "the shell stays on to read files")
            (is (empty? (select-keys options [:tools :permission-mode :max-turns])))
            (is (= :unsupported (:hooks result)))))
        (testing "--ambient keeps the user's settings out the way recipe turns did before :context"
          (run {:provider :claude :ambient true})
          (is (= {:mode :ambient} (:context (first @requests))))
          (is (= ["project" "local"] (:setting-sources (:provider-options (first @requests)))))
          (run {:provider :codex :ambient true})
          (is (true? (:ignore-user-config (:provider-options (first @requests))))))
        (testing "--dir is resolved against the current directory, relative or absolute"
          (run {:provider :claude :dir "sub"})
          (is (= (.getCanonicalPath sub) (:cwd (first @requests))))
          (run {:provider :claude :dir (.getPath sub)})
          (is (= (.getCanonicalPath sub) (:cwd (first @requests)))))
        (testing "a missing --dir fails before any turn"
          (is (= :invalid-input (:kind (error-data #(run {:provider :claude :dir "nope"})))))
          (is (empty? @requests)))))))

(deftest a-callers-disabled-features-stay-disabled
  (load!)
  (with-directory
    (fn [dir]
      (let [requests (atom [])]
        (with-redefs [config/user-file (constantly (io/file dir "missing.edn"))
                      clajent.core/run! (fn [request & _] (swap! requests conj request) {:status :completed :data answer})]
          ((var-of 'ask!) dir "why" {:fragment {:provider :codex
                                                :provider-options {:disabled-features ["shell_tool" "view_image"]}}
                                     :tier :default}))
        (is (= ["shell_tool" "view_image" "apps" "multi_agent"]
               (get-in (first @requests) [:provider-options :disabled-features]))
            "the fragment's features and the #{:read} set's")))))

(deftest ask-max-turns
  (load!)
  (with-directory
    (fn [dir]
      (let [requests (atom [])
            run (fn [opts outcome]
                  (reset! requests [])
                  (with-redefs [skills/config-dir (constantly (io/file dir "no-user"))
                                config/user-file (constantly (io/file dir "missing.edn"))
                                clajent.core/run! (fn [request & _] (swap! requests conj request) outcome)]
                    (in-dir dir #((var-of '-main) (merge {:question ["why"] :tier :default :provider :claude} opts)))))
            completed {:status :completed :data answer}
            turns #(get-in (first @requests) [:provider-options :max-turns])]
        (testing "30 turns, else --max-turns, else :recipes ask :max-turns in the current directory's cj.edn"
          (run {} completed)
          (is (= 30 (turns)))
          (run {:max-turns 50} completed)
          (is (= 50 (turns)))
          (write! dir ".cj/cj.edn" "{:recipes {ask {:max-turns 45}}}")
          (run {} completed)
          (is (= 45 (turns)))
          (is (= :invalid-input (:kind (error-data #(run {:max-turns 201} completed))))))
        (testing "a turn that reaches the limit keeps its last text and the result hints"
          (let [result (run {} {:status :failed :text "partial" :error {:kind :max-turns :message "Reached maximum number of turns (45)"}})]
            (is (= "partial" (:text result)))
            (is (str/includes? (:hint result) ":recipes ask {:max-turns N}"))))))))

(deftest ask-without-data-keeps-text-error-and-hooks-reason
  (load!)
  (with-directory
    (fn [dir]
      (with-redefs [clajent.core/run! (fn [_ & _]
                                        {:status :failed :text "partial" :error {:kind :timeout}})]
        (let [result ((var-of 'ask!) dir "why"
                      {:fragment {:provider :claude :provider-options {:settings "/tmp/settings.json"}}
                       :tier :default})]
          (is (= :failed (:status result)))
          (is (= "partial" (:text result)))
          (is (not (contains? result :answer)))
          (is (= {:kind :timeout} (:error result)))
          (is (= :skipped (:hooks result)))
          (is (string? (:hooks-reason result)))
          (is (not (contains? result :denied))))))))
