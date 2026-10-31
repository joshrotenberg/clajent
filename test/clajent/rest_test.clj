(ns clajent.rest-test
  "clajent.rest against a local HTTP double, and the recipe turns that run
  as direct API calls on a tier with :engine :api. No test reaches a real
  API or starts a provider CLI."
  (:require [clajent.cli.config :as config]
            [clajent.cli.receipts :as receipts]
            [clajent.cli.recipes :as recipes]
            [clajent.cli.skills :as skills]
            [clajent.cli.turn :as turn]
            [clajent.cli-recall-test :refer [homes!]]
            [clajent.core]
            [clajent.http :as http]
            [clajent.rest :as rest]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private api-key "sk-test-not-a-real-key-0123456789")

;; The double listens on 127.0.0.1 over plain HTTP.
(def ^:private local {:allow-http? true :allow-private? true})

(defn- with-api
  "Call (f server seen) with a local API double: (reply request) answers
  each request, {:path :headers :body}, :body read as JSON, with
  {:status :body :headers}, a :body map sent as JSON; seen is an atom of
  the requests so far."
  [reply f]
  (let [seen (atom [])
        server (http/serve! {:handler (fn [req]
                                        (let [r (assoc (select-keys req [:path :headers])
                                                       :body (json/read-str (:body req)))
                                              _ (swap! seen conj r)
                                              {:keys [status body headers]} (reply r)]
                                          {:status (or status 200)
                                           :headers (merge {"content-type" "application/json"} headers)
                                           :body (if (string? body) body (json/write-str body))}))})]
    (try (f server seen) (finally (http/stop! server 0)))))

(defn- call [server provider & {:as more}]
  (rest/run! (merge {:provider provider :model "test-model" :api-key api-key :prompt "Say hi"
                     :url (str (:url server) "/v1") :http local}
                    more)))

(defn- claude-ok
  ([data] (claude-ok data {"input_tokens" 1000 "output_tokens" 200}))
  ([data usage]
   {:body {"id" "msg_1" "type" "message" "role" "assistant"
           "content" [{"type" "tool_use" "id" "toolu_1" "name" "structured_output" "input" data}]
           "stop_reason" "tool_use" "usage" usage}}))

(defn- codex-ok [data]
  {:body {"id" "resp_1" "status" "completed"
          "output" [{"type" "reasoning" "summary" []}
                    {"type" "message" "role" "assistant"
                     "content" [{"type" "output_text" "text" (json/write-str data)}]}]
          "usage" {"input_tokens" 1000 "output_tokens" 200
                   "input_tokens_details" {"cached_tokens" 0} "output_tokens_details" {"reasoning_tokens" 50}}}})

(def ^:private schema
  {"type" "object" "additionalProperties" false "required" ["city"] "properties" {"city" {"type" "string"}}})

(deftest claude-structured-output-is-one-forced-tool-call
  (with-api (fn [_] (claude-ok {"city" "Paris"}))
    (fn [server seen]
      (let [result (call server :claude :output-schema schema :price {:input 3 :output 15})
            [{:keys [path headers body]}] @seen]
        (is (= "/v1" path))
        (is (= api-key (get headers "x-api-key")))
        (is (= rest/anthropic-version (get headers "anthropic-version")))
        (is (= {"model" "test-model" "max_tokens" rest/default-max-tokens
                "messages" [{"role" "user" "content" "Say hi"}]
                "tools" [{"name" "structured_output" "description" "Give the answer as this tool's input."
                          "input_schema" schema}]
                "tool_choice" {"type" "tool" "name" "structured_output"}}
               body)
            "the prompt, the schema as the one forced tool, the model and max_tokens; no system prompt")
        (is (= {:status :completed :provider :claude :model "test-model" :text "" :data {"city" "Paris"}
                :usage {:input-tokens 1000 :output-tokens 200} :cost-usd 0.006M
                :session nil :context {:mode :api} :http-status 200}
               (dissoc result :duration-ms)))
        (is (nat-int? (:duration-ms result)))))))

(deftest codex-structured-output-is-a-strict-json-schema
  (with-api (fn [_] (codex-ok {"city" "Paris"}))
    (fn [server seen]
      (let [result (call server :codex :output-schema schema :max-tokens 500 :price {:input 1.25 :output 10})
            [{:keys [headers body]}] @seen]
        (is (= (str "Bearer " api-key) (get headers "authorization")))
        (is (nil? (get headers "x-api-key")))
        (is (= {"model" "test-model" "input" "Say hi" "max_output_tokens" 500 "store" false
                "text" {"format" {"type" "json_schema" "name" "output" "schema" schema "strict" true}}}
               body)
            "nothing is stored and there are no tools")
        (is (= :completed (:status result)))
        (is (= {"city" "Paris"} (:data result)))
        (is (= {:input-tokens 1000 :output-tokens 200 :cached-input-tokens 0 :reasoning-output-tokens 50}
               (:usage result)))
        (is (= 0.00325M (:cost-usd result)))
        (is (= {:mode :api} (:context result)))))))

(deftest a-turn-without-a-schema-returns-text
  (with-api (fn [{:keys [path]}]
              (if (= "/claude" path)
                {:body {"content" [{"type" "text" "text" "Hi"} {"type" "text" "text" " there"}]
                        "stop_reason" "end_turn" "usage" {"input_tokens" 3 "output_tokens" 2}}}
                {:body {"status" "completed"
                        "output" [{"type" "message" "content" [{"type" "output_text" "text" "Hi"}]}]}}))
    (fn [server seen]
      (let [claude (call server :claude :url (str (:url server) "/claude"))
            codex (call server :codex :url (str (:url server) "/codex"))]
        (is (= [:completed "Hi there" false] [(:status claude) (:text claude) (contains? claude :data)]))
        (is (nil? (:cost-usd claude)) "no price, no cost")
        (is (= [:completed "Hi" nil] [(:status codex) (:text codex) (:usage codex)]))
        (is (not-any? #(contains? (:body %) "tools") @seen))
        (is (not (contains? (:body (second @seen)) "text")))))))

(deftest errors-are-classified-by-status-and-type
  (let [cases [[:claude 429 {"type" "error" "error" {"type" "rate_limit_error" "message" "Slow down"}} :capacity]
               [:claude 529 {"type" "error" "error" {"type" "overloaded_error" "message" "Overloaded"}} :capacity]
               [:claude 503 "Service Unavailable" :capacity]
               [:codex 429 {"error" {"type" "requests" "code" "rate_limit_exceeded" "message" "Rate limit"}} :capacity]
               [:codex 503 {"error" {"message" "Overloaded"}} :capacity]
               [:claude 402 {"type" "error" "error" {"type" "billing_error" "message" "Billing"}} :usage-limit]
               [:codex 429 {"error" {"type" "insufficient_quota" "code" "insufficient_quota" "message" "Quota"}} :usage-limit]
               [:codex 400 {"error" {"type" "invalid_request_error" "code" "invalid_json_schema" "message" "Bad schema"}}
                :invalid-schema]
               [:claude 401 {"type" "error" "error" {"type" "authentication_error" "message" "invalid x-api-key"}} :provider]
               [:claude 400 {"type" "error" "error" {"type" "invalid_request_error" "message" "Credit balance is too low"}}
                :provider]]]
    (doseq [[provider status body kind] cases]
      (with-api (fn [_] {:status status :body body})
        (fn [server _]
          (let [result (call server provider :output-schema schema)]
            (is (= [:failed kind status] [(:status result) (get-in result [:error :kind]) (:http-status result)])
                (str provider " " status))
            (is (= (if (map? body) (get-in body ["error" "message"]) (str "HTTP " status))
                   (get-in result [:error :message])))
            (is (nil? (:cost-usd result)))))))
    (testing "a Responses API reply that failed is classified the same way"
      (with-api (fn [_] {:body {"status" "failed" "error" {"code" "server_is_overloaded" "message" "Busy"}}})
        (fn [server _]
          (is (= {:kind :capacity :message "Busy"} (:error (call server :codex)))))))))

(deftest replies-that-are-not-the-answer-fail
  (testing "a Claude schema whose root is not an object fails without a request"
    (with-api (fn [_] (claude-ok {}))
      (fn [server seen]
        (let [result (call server :claude :output-schema {"type" "array" "items" {"type" "string"}})]
          (is (= :invalid-schema (get-in result [:error :kind])))
          (is (empty? @seen))))))
  (doseq [[what provider reply kind]
          [["a Claude reply cut at max_tokens" :claude
            {:body {"content" [{"type" "tool_use" "name" "structured_output" "input" {}}] "stop_reason" "max_tokens"
                    "usage" {"input_tokens" 10 "output_tokens" 16384}}}
            :max-tokens]
           ["a Codex reply cut at max_output_tokens" :codex
            {:body {"status" "incomplete" "incomplete_details" {"reason" "max_output_tokens"} "output" []
                    "usage" {"input_tokens" 10 "output_tokens" 16384}}}
            :max-tokens]
           ["a Claude reply without the tool call" :claude
            {:body {"content" [{"type" "text" "text" "{}"}] "stop_reason" "end_turn"}} :decode]
           ["a Codex reply that is not JSON" :codex
            {:body {"status" "completed" "output" [{"type" "message" "content" [{"type" "output_text" "text" "nope"}]}]}}
            :decode]
           ["a Claude refusal" :claude {:body {"content" [] "stop_reason" "refusal"}} :provider]
           ["a Codex refusal" :codex
            {:body {"status" "completed" "output" [{"type" "message" "content" [{"type" "refusal" "refusal" "No"}]}]}}
            :provider]
           ["a body that is not JSON" :claude {:body "<html>"} :protocol]]]
    (testing what
      (with-api (fn [_] reply)
        (fn [server _]
          (let [result (call server provider :output-schema schema :price {:input 1 :output 1})]
            (is (= [:failed kind] [(:status result) (get-in result [:error :kind])]))
            (is (not (contains? result :data)))
            (when (= :max-tokens kind)
              (is (= 0.016394M (:cost-usd result)) "the tokens a cut reply used are still paid for"))))))))

(deftest no-response-and-redirects-fail-without-following
  (testing "a reply slower than :timeout-ms"
    (with-api (fn [_] (Thread/sleep 1000) (claude-ok {}))
      (fn [server _]
        (is (= :timeout (get-in (call server :claude :timeout-ms 200) [:error :kind]))))))
  (testing "a server that is gone"
    (let [url (with-api (fn [_] (claude-ok {})) (fn [server _] (:url server)))
          result (rest/run! {:provider :claude :model "m" :api-key api-key :prompt "p" :url url :http local})]
      (is (= :transport (get-in result [:error :kind])))))
  (testing "a redirect is a failed result, not followed"
    (with-api (fn [_] {:status 307 :headers {"location" "http://127.0.0.1:1/elsewhere"} :body ""})
      (fn [server seen]
        (let [result (call server :claude)]
          (is (= [:failed :provider 307] [(:status result) (get-in result [:error :kind]) (:http-status result)]))
          (is (= 1 (count @seen))))))))

(deftest the-api-key-never-reaches-a-result
  (with-api (fn [{:keys [path headers]}]
              (let [sent (or (get headers "x-api-key") (get headers "authorization"))]
                (case path
                  "/error" {:status 401 :body {"type" "error" "error" {"type" "authentication_error"
                                                                      "message" (str "Bad key " sent)}}}
                  "/text" {:body {"content" [{"type" "text" "text" (str "You sent " sent)}] "stop_reason" "end_turn"}}
                  {:body {"status" "failed" "error" {"code" "x" "message" (str "Key " sent)}}})))
    (fn [server seen]
      (let [results [(call server :claude :url (str (:url server) "/error"))
                     (call server :claude :url (str (:url server) "/text"))
                     (call server :codex :url (str (:url server) "/codex"))]]
        (is (= 3 (count @seen)))
        (is (every? #(str/includes? (pr-str (:headers %)) api-key) @seen) "the key was sent")
        (is (not-any? #(str/includes? (pr-str %) api-key) results))
        (is (= ["Bad key [redacted]" "You sent [redacted]" "Key Bearer [redacted]"]
               [(get-in results [0 :error :message]) (get-in results [1 :text]) (get-in results [2 :error :message])])))))
  (testing "a request that cannot be made throws without the key"
    (let [bad (str api-key "\nX-Injected: 1")
          data (error-data #(rest/run! {:provider :claude :model "m" :api-key bad :prompt "p"
                                        :url "http://127.0.0.1:1" :http local}))]
      (is (= :invalid-input (:kind data)))
      (is (not (str/includes? (pr-str data) api-key))))))

(deftest requests-are-checked-before-any-call
  (doseq [bad [{:provider :gemini} {:model ""} {:prompt nil} {:api-key " "} {:max-tokens 0}
               {:output-schema "{}"} {:price {:input -1 :output 1}} {:price {:input 1/3 :output 1}}
               {:http {:url "x"}} {:surprise true}]]
    (is (= :invalid-input (:kind (error-data #(rest/run! (merge {:provider :claude :model "m" :api-key "k" :prompt "p"}
                                                                bad)))))
        (pr-str bad))))

(deftest turns-are-priced-and-capped
  (testing "price finds an entry, or a dated id's undated entry"
    (is (= {:input 3M :output 15M} (rest/price "claude-sonnet-4-5" rest/prices)))
    (is (= {:input 3M :output 15M} (rest/price "claude-sonnet-4-5-20250929" rest/prices)))
    (is (= {:input 1.25M :output 10M} (rest/price "gpt-5-2025-08-07" rest/prices)))
    (is (nil? (rest/price "unknown-model" rest/prices))))
  (testing "cost counts input, output and Claude's cache tokens"
    (is (= 0.006M (rest/cost {:input-tokens 1000 :output-tokens 200} {:input 3 :output 15})))
    (is (= 0.00265M (rest/cost {:input-tokens 1000 :output-tokens 200 :cache-creation-input-tokens 1000
                                :cache-read-input-tokens 1000}
                               {:input 1 :output 1.5})))
    (is (nil? (rest/cost {:input-tokens 1} nil)))
    (is (nil? (rest/cost nil {:input 1 :output 1}))))
  (testing "budget-max-tokens leaves the input's most and gives the rest to output"
    (let [request {:prompt "x"}]
      (is (= 1025 (rest/input-bound request)))
      (is (= (+ 1025 (count (json/write-str schema))) (rest/input-bound (assoc request :output-schema schema))))
      ;; (0.01 - 1025 * 1e-6) / 2e-6
      (is (= 4487 (rest/budget-max-tokens request {:input 1 :output 2} 0.01M 16384)))
      (is (= 16384 (rest/budget-max-tokens request {:input 1 :output 2} 10 16384)) "never more than cap")
      (is (= 16384 (rest/budget-max-tokens request {:input 1 :output 0} 0.01M 16384)) "free output: cap")
      (is (nil? (rest/budget-max-tokens request {:input 1 :output 2} 0.002M 16384)) "too little for min-output-tokens")
      (is (nil? (rest/budget-max-tokens request {:input 1 :output 2} 0.0001M 16384)) "too little for the input")
      (is (= 100 (rest/budget-max-tokens request {:input 1 :output 2} 0.002M 100)) "a cap below the minimum is enough"))))

;;;; Engine

(deftest engine-and-api-settings-come-from-the-user-config
  (testing "a tier's own :engine, else its :default's when the tier is not configured"
    (let [c {:tiers {:default {:engine :api} :fast {:provider :claude} :strong {:engine :cli}}}]
      (is (= :api (config/engine c nil)))
      (is (= :api (config/engine c :default)))
      (is (= :api (config/engine c :unconfigured)))
      (is (= :cli (config/engine c :fast)) "a configured tier without :engine runs on the CLI")
      (is (= :cli (config/engine c :strong)))
      (is (= :cli (config/engine {} :default)))
      (is (= :invalid-config (:kind (error-data #(config/engine {:tiers {:default {:engine :rest}}} nil)))))))
  (testing ":api settings are checked, and prices read as BigDecimal"
    (is (= {:claude {:key-command ["k"]} :prices {"m" {:input 0.4M :output 3M}}}
           (config/api-settings {:api {:claude {:key-command ["k"]} :prices {"m" {:input 0.4 :output 3}}}})))
    (is (= {} (config/api-settings {})))
    (doseq [bad [[] {:gemini {}} {:claude {:key "k"}} {:claude {:key-command "k"}} {:codex {:key-command []}}
                 {:prices {"m" {:input 1}}} {:prices {"m" {:input -1 :output 1}}} {:prices {:m {:input 1 :output 1}}}]]
      (is (= :invalid-config (:kind (error-data #(config/api-settings {:api bad})))) (pr-str bad)))
    (is (= 2 (count (config/api-problems {:api {:prices []} :tiers {:default {:engine :fast}}})))))
  (testing "the key is the environment's, else what :key-command prints, else nil"
    (with-redefs [config/api-key-env (fn [p] (when (= :claude p) " sk-env \n"))]
      (is (= "sk-env" (config/api-key :claude {:claude {:key-command ["/bin/sh" "-c" "exit 1"]}}))))
    (with-redefs [config/api-key-env (constantly nil)]
      (is (= "sk-from-command" (config/api-key :codex {:codex {:key-command ["/bin/sh" "-c" "printf 'sk-from-command\\n'"]}})))
      (is (nil? (config/api-key :claude {})))
      (let [e (try (config/api-key :claude {:claude {:key-command ["/bin/sh" "-c" "echo secret-output; exit 3"]}})
                   (catch clojure.lang.ExceptionInfo e e))]
        (is (= :invalid-config (:kind (ex-data e))))
        (is (not (str/includes? (str (ex-message e) (pr-str (ex-data e))) "secret-output"))
            "the command's output is not in the error")))))

(defn- with-engine
  "Call (f server seen cli) with a user cj.edn in dir (config, an EDN map),
  the API key key (nil for none) in the environment, API turns sent to a
  local double answering with (reply request), and clajent.core/run!, the
  CLI path, recording its requests in cli and answering with cli-reply."
  [dir config key reply cli-reply f]
  (let [user (write! dir "user/cj.edn" (pr-str config))
        cli (atom [])]
    (with-api reply
      (fn [server seen]
        (with-redefs [config/user-file (constantly (io/file user))
                      config/api-key-env (fn [p] (when (= :claude p) key))
                      turn/api-endpoint (fn [_] {:url (str (:url server) "/v1") :http local})
                      clajent.core/run! (fn [request & _] (swap! cli conj request) cli-reply)]
          (f server seen cli))))))

(defn- in-dir [dir f]
  (let [user-dir (System/getProperty "user.dir")]
    (try (System/setProperty "user.dir" dir) (f)
         (finally (System/setProperty "user.dir" user-dir)))))

(def ^:private contact
  "{\"type\": \"object\", \"required\": [\"name\"], \"properties\": {\"name\": {\"type\": \"string\"}}}")

(defn- prompt-of [request] (get-in request [:body "messages" 0 "content"]))

(defn- extract-file [request] (second (re-find #"Document: (\S+)" (str (prompt-of request)))))

(def ^:private api-tier
  {:tiers {:default {:provider :claude :model "test-model" :engine :api}}
   :api {:prices {"test-model" {:input 1 :output 2}}}})

(deftest extract-turns-run-as-api-calls-on-an-api-tier
  (recipes/load-recipe! (str (skills/source-root) "/recipes/extract.clj"))
  (with-directory
    (fn [dir]
      (let [main @(ns-resolve 'cj.recipes.extract '-main)
            extract (fn [opts] (in-dir dir #(main (merge {:schema "contact.json" :concurrency 1 :tier :default
                                                          :provider :claude :model "test-model"}
                                                         opts))))]
        (write! dir "contact.json" contact)
        (write! dir "a.txt" "Text of a.txt")
        (write! dir "b.txt" "Text of b.txt")
        (testing "each file is one API call with the strict schema as its tool, checked as before"
          (with-engine dir api-tier api-key
            (fn [request] (claude-ok (if (= "a.txt" (extract-file request)) {"name" "Ada"} {"name" 7})))
            {:status :completed}
            (fn [_ seen cli]
              (let [result (extract {:file ["a.txt" "b.txt"]})
                    [a b] (:results result)
                    strict ((deref (ns-resolve 'cj.recipes.extract 'strict)) (json/read-str contact))]
                (is (empty? @cli) "no CLI turn")
                (is (= 2 (count @seen)))
                (is (= strict (get-in (first @seen) [:body "tools" 0 "input_schema"]) (:schema result)))
                (is (str/includes? (prompt-of (first @seen)) "<document>\nText of a.txt\n</document>"))
                (is (= {:file "a.txt" :status :accepted :data {"name" "Ada"} :provider :claude :hooks :off
                        :cost-usd 0.0014M}
                       a))
                (is (= [:rejected [{:path ["name"] :problem "expected string"}]] [(:status b) (:problems b)])
                    "data that does not match the schema is rejected")
                (is (= {:mode :api :capabilities #{}} (:context result)))
                (is (= 0.0028M (:cost-usd result)))
                (is (not (str/includes? (pr-str result) api-key)))))))
        (testing "a budget caps max_tokens at what the turn's share can pay for, and is spent exactly"
          (with-engine dir api-tier api-key (fn [_] (claude-ok {"name" "Ada"})) {:status :completed}
            (fn [_ seen _]
              (let [result (extract {:file ["a.txt"] :budget-usd 0.01})
                    sent (:body (first @seen))
                    expected (rest/budget-max-tokens {:prompt (prompt-of (first @seen))
                                                      :output-schema (get-in sent ["tools" 0 "input_schema"])}
                                                     {:input 1 :output 2} 0.01M rest/default-max-tokens)]
                (is (< 1000 expected rest/default-max-tokens))
                (is (= expected (get sent "max_tokens")))
                (is (= {:limit 0.01M :spent 0.0014M} (:budget result)))
                (is (empty? (:warnings result)))))))
        (testing "a budget too small for the input starts no call"
          (with-engine dir api-tier api-key (fn [_] (claude-ok {"name" "Ada"})) {:status :completed}
            (fn [_ seen _]
              (let [result (extract {:file ["a.txt"] :budget-usd 0.001})]
                (is (empty? @seen))
                (is (= [:failed :budget] [(get-in result [:results 0 :status]) (get-in result [:results 0 :error :kind])]))))))
        (testing "a model with no price runs uncapped, and the result says the budget did not limit it"
          (with-engine dir (update api-tier :api dissoc :prices) api-key (fn [_] (claude-ok {"name" "Ada"})) {:status :completed}
            (fn [_ seen _]
              (let [result (extract {:file ["a.txt"] :budget-usd 1})]
                (is (= rest/default-max-tokens (get-in (first @seen) [:body "max_tokens"])))
                (is (nil? (get-in result [:results 0 :cost-usd])))
                (is (some #(str/includes? % "No price is known for test-model") (:warnings result)))))))
        (testing "429 and 529 fail with :capacity, and a usage limit stops the run"
          (doseq [status [429 529]]
            (with-engine dir api-tier api-key (fn [_] {:status status :body {"error" {"type" "x" "message" "busy"}}}) {}
              (fn [_ _ _]
                (is (= :capacity (get-in (extract {:file ["a.txt"]}) [:results 0 :error :kind]))))))
          (with-engine dir api-tier api-key
            (fn [_] {:status 402 :body {"type" "error" "error" {"type" "billing_error" "message" "Billing"}}}) {}
            (fn [_ seen _]
              (let [result (extract {:file ["a.txt" "b.txt"]})]
                (is (= 1 (count @seen)))
                (is (= [:interrupted :not-started] (mapv :status (:results result))))
                (is (= :interrupted (:status result)))))))
        (testing "without an API key the turns run through the CLI"
          (with-engine dir api-tier nil (fn [_] (claude-ok {"name" "Ada"})) {:status :completed :data {"name" "Ada"}}
            (fn [_ seen cli]
              (let [result (extract {:file ["a.txt"]})]
                (is (empty? @seen))
                (is (= 1 (count @cli)))
                (is (= [] (get-in (first @cli) [:provider-options :tools])))
                (is (= :hermetic (get-in (first @cli) [:context :mode])))
                (is (= :attached (get-in result [:results 0 :hooks])))))))
        (testing "a tier on the CLI engine runs through the CLI"
          (with-engine dir (assoc-in api-tier [:tiers :default :engine] :cli) api-key (fn [_] (claude-ok {})) {:status :completed}
            (fn [_ seen cli]
              (extract {:file ["a.txt"]})
              (is (empty? @seen))
              (is (= 1 (count @cli))))))
        (testing "a project's .cj/cj.edn cannot turn the API engine on"
          (write! dir ".cj/cj.edn" (pr-str api-tier))
          (try
            (with-engine dir (update api-tier :tiers update :default dissoc :engine) api-key (fn [_] (claude-ok {}))
              {:status :completed}
              (fn [_ seen cli]
                (extract {:file ["a.txt"]})
                (is (empty? @seen))
                (is (= 1 (count @cli)))))
            (finally (.delete (io/file dir ".cj/cj.edn")))))))))

(deftest recall-runs-its-summary-as-an-api-call
  (recipes/load-recipe! (str (skills/source-root) "/recipes/recall.clj"))
  (with-directory
    (fn [dir]
      (let [recall! @(ns-resolve 'cj.recipes.recall 'recall!)
            summary {"summary" "Parser tests pass." "decisions" [] "open_threads" [] "findings" []}
            ctx (homes! dir)
            run (fn [fragment opts]
                  (recall! dir ctx {:query ["parser"] :limit 10}
                           (merge {:fragment fragment :tier :default :store {:root (str dir "/context")}} opts)))]
        (testing "Codex: the Responses API with nothing stored, so the turn is not in the archive it reads"
          (with-engine dir (assoc-in api-tier [:tiers :default :provider] :codex) nil (fn [_] (codex-ok summary)) {}
            (fn [_ seen cli]
              (with-redefs [config/api-key-env (fn [p] (when (= :codex p) api-key))]
                (let [result (run {:provider :codex :model "test-model"} {:budget (turn/budget 1)})
                      sent (:body (first @seen))]
                  (is (empty? @cli))
                  (is (false? (get sent "store")))
                  (is (= @(ns-resolve 'cj.recipes.recall 'schema) (get-in sent ["text" "format" "schema"])))
                  (is (str/includes? (get sent "input") "searched for: parser"))
                  (is (= [:completed summary :off] [(:status result) (:recall result) (:hooks result)]))
                  (is (= {:mode :api :capabilities #{}} (:context result)))
                  (is (= 0.0014M (:cost-usd result)))
                  (is (= {:limit 1M :spent 0.0014M} (:budget result)))
                  (is (not-any? #(str/includes? % "Codex reports no cost") (:warnings result))
                      "a priced Codex API turn is within the budget"))))))
        (testing "receipts record the API turn, without the key"
          (with-engine dir api-tier api-key (fn [_] (claude-ok summary)) {}
            (fn [_ _ _]
              (let [out (java.io.StringWriter.)
                    result (receipts/with-receipts out #(run {:provider :claude :model "test-model"} {}))
                    rs (receipts/parse (str out))]
                (is (= :completed (:status result)))
                (is (= [:start :finish] (mapv :cj/receipt rs)))
                (is (= {:provider :claude :model "test-model" :engine :api :tier :default}
                       (select-keys (first rs) [:provider :model :engine :tier])))
                (is (= {} (get-in (first rs) [:envelope :providers])))
                (is (= :completed (:status (second rs))))
                (is (apply = (map :turn-id rs)))
                (is (not (str/includes? (str out) api-key)))))))))))
