(ns clajent.rest-test
  "clajent.rest against a local HTTP double, and the recipe turns that run
  as direct API calls on a tier with :engine :api. No test reaches a real
  API or starts a provider CLI."
  (:require [clajent.cli-support :refer [cj!]]
            [clajent.cli.config :as config]
            [clajent.cli.receipts :as receipts]
            [clajent.cli.recipes :as recipes]
            [clajent.cli.runs :as runs]
            [clajent.cli.skills :as skills]
            [clajent.cli.turn :as turn]
            [clajent.cli-recall-test :refer [homes!]]
            [clajent.core]
            [clajent.http :as http]
            [clajent.rest :as rest]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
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
  "A Messages API reply whose text is data as JSON, as the json_schema
  output format gives it."
  ([data] (claude-ok data {"input_tokens" 1000 "output_tokens" 200}))
  ([data usage]
   {:body {"id" "msg_1" "type" "message" "role" "assistant"
           "content" [{"type" "text" "text" (json/write-str data)}]
           "stop_reason" "end_turn" "usage" usage}}))

(defn- codex-ok [data]
  {:body {"id" "resp_1" "status" "completed"
          "output" [{"type" "reasoning" "summary" []}
                    {"type" "message" "role" "assistant"
                     "content" [{"type" "output_text" "text" (json/write-str data)}]}]
          "usage" {"input_tokens" 1000 "output_tokens" 200
                   "input_tokens_details" {"cached_tokens" 0} "output_tokens_details" {"reasoning_tokens" 50}}}})

(def ^:private schema
  {"type" "object" "additionalProperties" false "required" ["city"] "properties" {"city" {"type" "string"}}})

(deftest claude-structured-output-is-the-json-schema-output-format
  (with-api (fn [_] (claude-ok {"city" "Paris"}))
    (fn [server seen]
      (let [result (call server :claude :output-schema schema :price {:input 3 :output 15})
            [{:keys [path headers body]}] @seen]
        (is (= "/v1" path))
        (is (= api-key (get headers "x-api-key")))
        (is (= rest/anthropic-version (get headers "anthropic-version")))
        (is (= {"model" "test-model" "max_tokens" rest/default-max-tokens
                "messages" [{"role" "user" "content" "Say hi"}]
                "output_config" {"format" {"type" "json_schema" "schema" schema}}}
               body)
            "the prompt, the schema as the output format, the model and max_tokens")
        (is (not-any? #(contains? body %) ["tools" "tool_choice" "system" "thinking" "temperature" "top_p" "top_k"])
            "no tools, no forced tool choice, no system prompt, no thinking and no sampling settings")
        (is (= {:status :completed :provider :claude :model "test-model" :text "{\"city\":\"Paris\"}"
                :data {"city" "Paris"}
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

(deftest cached-input-is-priced-at-its-own-price
  (with-api (fn [_] (update-in (codex-ok {"city" "Paris"}) [:body "usage"] assoc
                               "input_tokens" 1000 "output_tokens" 0 "input_tokens_details" {"cached_tokens" 1000}))
    (fn [server _]
      (let [result (call server :codex :output-schema schema :price {:input 1.25 :output 10 :cached-input 0.125})]
        (is (= 1000 (get-in result [:usage :cached-input-tokens])))
        (is (= 0.000125M (:cost-usd result)) "1,000 cached tokens at 0.125, not 1.25")
        (is (= 0.00125M (:cost-usd (call server :codex :price {:input 1.25 :output 10})))
            "without a :cached-input price they cost the input price")))))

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
        (is (not-any? #(contains? (:body %) "output_config") @seen))
        (is (not (contains? (:body (second @seen)) "text")))))))

(deftest errors-are-classified-by-type-then-status
  (let [auth (fn [status] (str "HTTP " status ": the API did not accept the key, or the key may not make this request;"
                               " the API's message is left out, since it can quote part of the key"))
        cases [[:claude 429 {"type" "error" "error" {"type" "rate_limit_error" "message" "Slow down"}} :capacity]
               [:claude 529 {"type" "error" "error" {"type" "overloaded_error" "message" "Overloaded"}} :capacity]
               [:claude 529 "Overloaded" :capacity]
               [:claude 503 "Service Unavailable" :capacity]
               [:codex 429 {"error" {"type" "requests" "code" "rate_limit_exceeded" "message" "Rate limit"}} :capacity]
               [:codex 429 {"error" {"type" "tokens" "code" nil "message" "Rate limit"}} :capacity]
               [:codex 503 {"error" {"message" "Overloaded"}} :capacity]
               [:claude 402 {"type" "error" "error" {"type" "billing_error" "message" "Billing"}} :usage-limit]
               [:claude 402 "Payment Required" :usage-limit]
               [:claude 400 {"type" "error" "error" {"type" "billing_error" "message" "Billing"}} :usage-limit]
               [:claude 429 {"type" "error" "error" {"type" "billing_error" "message" "Billing"}} :usage-limit]
               [:codex 429 {"error" {"type" "insufficient_quota" "code" "insufficient_quota" "message" "Quota"}} :usage-limit]
               [:codex 400 {"error" {"type" "invalid_request_error" "code" "invalid_json_schema" "message" "Bad schema"}}
                :invalid-schema]
               [:claude 401 {"type" "error" "error" {"type" "authentication_error" "message" "invalid x-api-key"}} :provider]
               [:claude 403 {"type" "error" "error" {"type" "permission_error" "message" "Not allowed"}} :provider]
               [:claude 400 {"type" "error" "error" {"type" "invalid_request_error" "message" "Credit balance is too low"}}
                :provider]
               [:claude 500 {"type" "error" "error" {"type" "api_error" "message" "usage limit reached"}} :provider]]]
    (doseq [[provider status body kind] cases]
      (with-api (fn [_] {:status status :body body})
        (fn [server _]
          (let [result (call server provider :output-schema schema)]
            (is (= [:failed kind status] [(:status result) (get-in result [:error :kind]) (:http-status result)])
                (str provider " " status " " (pr-str body)))
            (is (= (cond (#{401 403} status) (auth status)
                         (map? body) (get-in body ["error" "message"])
                         :else (str "HTTP " status))
                   (get-in result [:error :message])))
            (is (nil? (:cost-usd result)))))))
    (testing "a Responses API reply that failed is classified the same way"
      (with-api (fn [_] {:body {"status" "failed" "error" {"code" "server_is_overloaded" "message" "Busy"}}})
        (fn [server _]
          (is (= {:kind :capacity :message "Busy"} (:error (call server :codex)))))))))

(deftest a-refusal-is-its-own-failure
  (testing "Claude: stop_reason refusal, with stop_details' category and explanation"
    (with-api (fn [_] {:body {"content" [] "stop_reason" "refusal"
                              "stop_details" {"type" "refusal" "category" "cyber" "explanation" "Not this one."}
                              "usage" {"input_tokens" 10 "output_tokens" 1}}})
      (fn [server _]
        (let [result (call server :claude :output-schema schema :price {:input 1 :output 1})]
          (is (= [:failed 200] [(:status result) (:http-status result)]))
          (is (= {:kind :refused :category "cyber" :message "The model declined the request: Not this one."}
                 (:error result)))
          (is (not (contains? result :data)) "a refusal is not read as data")
          (is (= 0.000011M (:cost-usd result)))))))
  (testing "Claude: without stop_details"
    (with-api (fn [_] {:body {"content" [{"type" "text" "text" "{}"}] "stop_reason" "refusal"}})
      (fn [server _]
        (let [result (call server :claude :output-schema schema)]
          (is (= {:kind :refused :message "The model declined the request"} (:error result)))
          (is (not (contains? result :data)))))))
  (testing "a Responses API refusal"
    (with-api (fn [_] {:body {"status" "completed"
                              "output" [{"type" "message" "content" [{"type" "refusal" "refusal" "No"}]}]}})
      (fn [server _]
        (is (= {:kind :refused :message "The model declined the request: No"} (:error (call server :codex :output-schema schema))))))))

(deftest replies-that-are-not-the-answer-fail
  (doseq [[what provider reply kind]
          [["a Claude reply cut at max_tokens" :claude
            {:body {"content" [{"type" "text" "text" "{\"city\": \"Par"}] "stop_reason" "max_tokens"
                    "usage" {"input_tokens" 10 "output_tokens" 16384}}}
            :max-tokens]
           ["a Codex reply cut at max_output_tokens" :codex
            {:body {"status" "incomplete" "incomplete_details" {"reason" "max_output_tokens"} "output" []
                    "usage" {"input_tokens" 10 "output_tokens" 16384}}}
            :max-tokens]
           ["a Claude reply whose text is not JSON" :claude
            {:body {"content" [{"type" "text" "text" "Here it is: Paris"}] "stop_reason" "end_turn"}} :decode]
           ["a Claude reply with no text" :claude {:body {"content" [] "stop_reason" "end_turn"}} :decode]
           ["a Codex reply that is not JSON" :codex
            {:body {"status" "completed" "output" [{"type" "message" "content" [{"type" "output_text" "text" "nope"}]}]}}
            :decode]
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

(def ^:private masked
  "The key as OpenAI's 401 message quotes it."
  (str "sk-test-****" (subs api-key (- (count api-key) 4))))

(deftest the-api-key-never-reaches-a-result
  (with-api (fn [{:keys [path headers]}]
              (let [sent (or (get headers "x-api-key") (get headers "authorization"))]
                (case path
                  "/error" {:status 401 :body {"type" "error" "error" {"type" "authentication_error"
                                                                      "message" (str "Bad key " sent)}}}
                  "/masked" {:status 401 :body {"error" {"type" "invalid_request_error" "code" "invalid_api_key"
                                                         "message" (str "Incorrect API key provided: " masked)}}}
                  "/forbidden" {:status 403 :body {"error" {"message" (str "Key " masked " may not")}}}
                  "/text" {:body {"content" [{"type" "text" "text" (str "You sent " sent)}] "stop_reason" "end_turn"}}
                  {:body {"status" "failed" "error" {"code" "x" "message" (str "Key " sent)}}})))
    (fn [server seen]
      (let [at #(str (:url server) %)
            results [(call server :claude :url (at "/error"))
                     (call server :claude :url (at "/text"))
                     (call server :codex :url (at "/codex"))
                     (call server :codex :url (at "/masked"))
                     (call server :codex :url (at "/forbidden"))]]
        (is (= 5 (count @seen)))
        (is (every? #(str/includes? (pr-str (:headers %)) api-key) @seen) "the key was sent")
        (is (not-any? #(str/includes? (pr-str %) api-key) results))
        (is (not-any? #(str/includes? (pr-str %) masked) results) "nor the masked key a 401 or 403 quotes")
        (is (not-any? #(str/includes? (pr-str %) "****") results))
        (is (= ["You sent [redacted]" "Key Bearer [redacted]"]
               [(get-in results [1 :text]) (get-in results [2 :error :message])]))
        (is (= [401 401 403] (map :http-status [(results 0) (results 3) (results 4)])))
        (is (every? #(str/starts-with? (get-in % [:error :message]) (str "HTTP " (:http-status %) ": the API did not accept"))
                    [(results 0) (results 3) (results 4)])
            "a 401 or 403 has a fixed message"))))
  (testing "structured output holding the key, in a value or a key, nested or not, on either API"
    (let [data {api-key {"note" (str "key " api-key)} "list" [api-key {"deeper" [(str "x" api-key "y")]}]}
          redacted {"[redacted]" {"note" "key [redacted]"} "list" ["[redacted]" {"deeper" ["x[redacted]y"]}]}]
      (doseq [[provider reply] [[:claude (claude-ok data)] [:codex (codex-ok data)]]]
        (with-api (fn [_] reply)
          (fn [server _]
            (let [result (call server provider :output-schema {"type" "object"})]
              (is (= :completed (:status result)) (str provider))
              (is (= redacted (:data result)) (str provider))
              (is (not (str/includes? (pr-str result) api-key)) (str provider))))))))
  (testing "a request that cannot be made throws without the key"
    (let [bad (str api-key "\nX-Injected: 1")
          data (error-data #(rest/run! {:provider :claude :model "m" :api-key bad :prompt "p"
                                        :url "http://127.0.0.1:1" :http local}))]
      (is (= :invalid-input (:kind data)))
      (is (not (str/includes? (pr-str data) api-key))))))

(deftest a-key-at-the-message-limit-is-redacted-whole
  (let [declined "The model declined the request: "
        ;; Padding that puts the key across character 2000 of the message.
        pad (fn [prefix] (apply str (repeat (- 1990 (count prefix)) "x")))
        message (fn [prefix] (str (pad prefix) api-key " and more"))]
    (with-api (fn [{:keys [path]}]
                (case path
                  "/error" {:status 400 :body {"type" "error" "error" {"type" "invalid_request_error"
                                                                      "message" (message "")}}}
                  "/failed" {:body {"status" "failed" "error" {"code" "x" "message" (message "")}}}
                  "/claude-refusal" {:body {"content" [] "stop_reason" "refusal"
                                            "stop_details" {"category" "cyber" "explanation" (message declined)}}}
                  "/codex-refusal" {:body {"status" "completed"
                                           "output" [{"type" "message"
                                                      "content" [{"type" "refusal" "refusal" (message declined)}]}]}}))
      (fn [server _]
        (doseq [[provider path prefix] [[:claude "/error" ""] [:codex "/failed" ""]
                                        [:claude "/claude-refusal" declined] [:codex "/codex-refusal" declined]]]
          (let [result (call server provider :url (str (:url server) path))
                cut (get-in result [:error :message])]
            (is (= (str prefix (pad prefix) "[redacted]") cut) path)
            (is (= 2000 (count cut)) path)
            (is (not (str/includes? (pr-str result) (subs api-key 0 8))) (str path ": no part of the key"))))))))

(deftest requests-are-checked-before-any-call
  (doseq [bad [{:provider :gemini} {:model ""} {:prompt nil} {:api-key " "} {:max-tokens 0}
               {:output-schema "{}"} {:price {:input -1 :output 1}} {:price {:input 1/3 :output 1}}
               {:price {:input 1 :output 1 :surprise 1}} {:price {:input 1 :output 1 :cached-input -1}}
               {:price {:input 1 :output 1 :long-context {:above 0 :input 1 :output 1}}}
               {:http {:url "x"}} {:surprise true}]]
    (is (= :invalid-input (:kind (error-data #(rest/run! (merge {:provider :claude :model "m" :api-key "k" :prompt "p"}
                                                                bad)))))
        (pr-str bad))))

(deftest turns-are-priced-and-capped
  (testing "the table has Claude entries only, and their date"
    (is (= "2026-10-06" rest/prices-as-of))
    (is (= {"claude-fable-5-1" [10M 50M] "claude-fable-5" [10M 50M] "claude-opus-5-5" [4M 20M]
            "claude-opus-5" [5M 25M] "claude-opus-4-8" [5M 25M] "claude-opus-4-7" [5M 25M]
            "claude-opus-4-6" [5M 25M] "claude-sonnet-5-5" [2M 10M] "claude-sonnet-5" [2M 10M]
            "claude-sonnet-4-6" [3M 15M] "claude-haiku-5-5" [0.1M 0.5M] "claude-haiku-4-5" [1M 5M]}
           (update-vals rest/prices (juxt :input :output))))
    (is (every? rest/price? (vals rest/prices))))
  (testing "price finds an entry, or a dated id's undated entry"
    (is (= {:input 2M :output 10M} (rest/price "claude-sonnet-5-5" rest/prices)))
    (is (= {:input 1M :output 5M} (rest/price "claude-haiku-4-5-20251001" rest/prices)))
    (is (nil? (rest/price "gpt-5" rest/prices)) "an OpenAI model has no built-in price")
    (let [openai {"gpt-test" {:input 1.25M :output 10M :cached-input 0.125M}}]
      (is (= {:input 1.25M :output 10M :cached-input 0.125M} (rest/price "gpt-test-2025-08-07" openai))
          "a caller's table, and an OpenAI-style date"))
    (is (nil? (rest/price "unknown-model" rest/prices)))
    (is (nil? (rest/price "sonnet" rest/prices)) "a CLI alias is not a model id"))
  (testing "price? takes optional cached-input and long-context prices"
    (is (rest/price? {:input 1 :output 2 :cached-input 0.1 :long-context {:above 10 :input 2 :output 4 :cached-input 0.2}}))
    (is (not-any? rest/price? [{:input 1} {:input 1 :output 2 :x 1} {:input 1 :output 2 :long-context {:input 1 :output 2}}
                               {:input 1 :output 2 :long-context {:above 1.5 :input 1 :output 2}} nil])))
  (testing "cost counts input, output, cached input and Claude's cache tokens"
    (is (= 0.006M (rest/cost {:input-tokens 1000 :output-tokens 200} {:input 3 :output 15})))
    (is (= 0.00265M (rest/cost {:input-tokens 1000 :output-tokens 200 :cache-creation-input-tokens 1000
                                :cache-read-input-tokens 1000}
                               {:input 1 :output 1.5})))
    (is (= 0.000125M (rest/cost {:input-tokens 1000 :cached-input-tokens 1000 :output-tokens 0}
                                {:input 1.25 :output 10 :cached-input 0.125})))
    (is (= 0.0018M (rest/cost {:input-tokens 1000 :cached-input-tokens 400 :output-tokens 100}
                              {:input 1.25 :output 10 :cached-input 0.125}))
        "600 input at 1.25, 400 cached at 0.125, 100 output at 10")
    (is (= 0.00125M (rest/cost {:input-tokens 1000 :cached-input-tokens 1000} {:input 1.25 :output 10}))
        "cached input without a :cached-input price costs the input price")
    (is (nil? (rest/cost {:input-tokens 1} nil)))
    (is (nil? (rest/cost nil {:input 1 :output 1}))))
  (testing "a prompt over :above is priced at the long-context prices, all of its tokens"
    (let [haiku (rest/price "claude-haiku-5-5" rest/prices)]
      (is (= 0.0105M (rest/cost {:input-tokens 100000 :output-tokens 1000} haiku)) "100,000 is not over")
      (is (= 0.0525005M (rest/cost {:input-tokens 100001 :output-tokens 1000} haiku)))
      (is (= 0.028M (rest/cost {:input-tokens 50000 :cache-read-input-tokens 60000} haiku))
          "Claude's cache tokens are part of the prompt")))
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
      (is (= 100 (rest/budget-max-tokens request {:input 1 :output 2} 0.002M 100)) "a cap below the minimum is enough")
      ;; (0.01 - 1025 * 2e-6) / 4e-6, since the input bound is over :above
      (is (= 1987 (rest/budget-max-tokens request {:input 1 :output 2 :long-context {:above 1000 :input 2 :output 4}}
                                          0.01M 16384)))
      (is (= 4487 (rest/budget-max-tokens request {:input 1 :output 2 :long-context {:above 2000 :input 2 :output 4}}
                                          0.01M 16384))))))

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
    (is (= {:prices {"m" {:input 0.4M :output 3M :cached-input 0.04M :long-context {:above 1000 :input 1M :output 6M}}}}
           (config/api-settings {:api {:prices {"m" {:input 0.4 :output 3 :cached-input 0.04
                                                      :long-context {:above 1000 :input 1 :output 6}}}}})))
    (is (= {} (config/api-settings {})))
    (doseq [bad [[] {:gemini {}} {:claude {:key "k"}} {:claude {:key-command "k"}} {:codex {:key-command []}}
                 {:prices {"m" {:input 1}}} {:prices {"m" {:input -1 :output 1}}} {:prices {:m {:input 1 :output 1}}}
                 {:prices {"m" {:input 1 :output 1 :extra 1}}}
                 {:prices {"m" {:input 1 :output 1 :long-context {:above -1 :input 1 :output 1}}}}]]
      (is (= :invalid-config (:kind (error-data #(config/api-settings {:api bad})))) (pr-str bad)))
    (is (= 2 (count (config/api-problems {:api {:prices []} :tiers {:default {:engine :fast}}})))))
  (testing "the key is the environment's, else what :key-command prints, else nil"
    (with-redefs [config/api-key-env (fn [p] (when (= :claude p) " sk-env \n"))]
      (is (= {:key "sk-env"} (config/api-key :claude {:claude {:key-command ["/bin/sh" "-c" "exit 1"]}}))))
    (with-redefs [config/api-key-env (constantly nil)]
      (is (= {:key "sk-from-command"} (config/api-key :codex {:codex {:key-command ["/bin/sh" "-c" "printf 'sk-from-command\\n'"]}})))
      (is (nil? (config/api-key :claude {})))))
  (testing "a command that fails, prints nothing or runs too long gives a problem without its output"
    (with-redefs [config/api-key-env (constantly nil)
                  config/key-command-timeout-ms 300]
      (doseq [[command problem] [[["/bin/sh" "-c" "echo secret-output; exit 3"] "exited with status 3"]
                                 [["/bin/sh" "-c" "printf '  \\n'; echo secret-output >&2"] "printed no key"]
                                 [["/bin/sh" "-c" "echo secret-output; exec sleep 5"] "did not finish in 300 ms"]
                                 [["/no/such/key-command-secret-output"] "failed"]]]
        (let [r (config/api-key :claude {:claude {:key-command command}})]
          (is (= [:problem] (keys r)) (pr-str command))
          (is (str/starts-with? (:problem r) (str ":api :claude :key-command " problem)) (pr-str r))
          (is (not (str/includes? (pr-str r) "secret-output")) "the command's output is not in the problem")))))
  (testing "a command runs once per process, even when it fails"
    (with-directory
      (fn [dir]
        (let [runs (io/file dir "runs.txt")
              command ["/bin/sh" "-c" (str "echo x >> '" runs "'; exit 1")]]
          (with-redefs [config/api-key-env (constantly nil)]
            (dotimes [_ 2] (config/api-key :claude {:claude {:key-command command}})))
          (is (= ["x"] (str/split-lines (slurp runs))))))))
  (testing "turns that ask at the same time share one run of the command"
    (with-directory
      (fn [dir]
        (let [runs (io/file dir "runs.txt")
              command ["/bin/sh" "-c" (str "echo x >> '" runs "'; sleep 0.5; echo sk-shared")]
              start (java.util.concurrent.CountDownLatch. 1)]
          (with-redefs [config/api-key-env (constantly nil)]
            (let [calls (doall (for [_ (range 4)]
                                 (future (.await start) (config/api-key :claude {:claude {:key-command command}}))))]
              (.countDown start)
              (is (= (repeat 4 {:key "sk-shared"}) (mapv deref calls)))))
          (is (= ["x"] (str/split-lines (slurp runs)))))))))

(defn- with-engine
  "Call (f server seen cli) with a user cj.edn in dir (config, an EDN map),
  read for tiers as well as for :engine and :api, the API key key (nil for
  none) in the environment, API turns sent to a local double answering with
  (reply request), and clajent.core/run!, the CLI path, recording its
  requests in cli and answering with cli-reply."
  [dir config key reply cli-reply f]
  (write! dir "user/cj.edn" (pr-str config))
  (let [cli (atom [])]
    (with-api reply
      (fn [server seen]
        (with-redefs [skills/config-dir (constantly (io/file dir "user"))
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

(defn- fell-back?
  "Whether warnings say that tier :default asked for the API engine but ran
  through the CLI because of why."
  [warnings why]
  (some #(and (str/starts-with? % "Tier :default has :engine :api, but ")
              (str/includes? % why)
              (str/ends-with? % "so its turns without tools ran through the provider CLI"))
        warnings))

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
        (testing "each file is one API call with the strict schema as its output format, checked as before"
          (with-engine dir api-tier api-key
            (fn [request] (claude-ok (if (= "a.txt" (extract-file request)) {"name" "Ada"} {"name" 7})))
            {:status :completed}
            (fn [_ seen cli]
              (let [result (extract {:file ["a.txt" "b.txt"]})
                    [a b] (:results result)
                    strict ((deref (ns-resolve 'cj.recipes.extract 'strict)) (json/read-str contact))]
                (is (empty? @cli) "no CLI turn")
                (is (= 2 (count @seen)))
                (is (= strict (get-in (first @seen) [:body "output_config" "format" "schema"]) (:schema result)))
                (is (str/includes? (prompt-of (first @seen)) "<document>\nText of a.txt\n</document>"))
                (is (= {:file "a.txt" :status :accepted :data {"name" "Ada"} :provider :claude :hooks :off
                        :cost-usd 0.0014M}
                       a))
                (is (= [:rejected [{:path ["name"] :problem "expected string"}]] [(:status b) (:problems b)])
                    "data that does not match the schema is rejected")
                (is (= {:mode :api :capabilities #{}} (:context result)))
                (is (= 0.0028M (:cost-usd result)))
                (is (not (fell-back? (:warnings result) "")))
                (is (not (str/includes? (pr-str result) api-key)))))))
        (testing "a budget caps max_tokens at what the turn's share can pay for, and is spent exactly"
          (with-engine dir api-tier api-key (fn [_] (claude-ok {"name" "Ada"})) {:status :completed}
            (fn [_ seen _]
              (let [result (extract {:file ["a.txt"] :budget-usd 0.01})
                    sent (:body (first @seen))
                    expected (rest/budget-max-tokens {:prompt (prompt-of (first @seen))
                                                      :output-schema (get-in sent ["output_config" "format" "schema"])}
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
        (testing "a model with no price runs through the CLI, so the budget is not bypassed, and the result says why"
          (with-engine dir (update api-tier :api dissoc :prices) api-key (fn [_] (claude-ok {"name" "Ada"}))
            {:status :completed :data {"name" "Ada"} :cost-usd 0.002M}
            (fn [_ seen cli]
              (let [result (extract {:file ["a.txt" "b.txt"] :budget-usd 1})]
                (is (empty? @seen) "no API call")
                (is (= 2 (count @cli)))
                (is (= {:limit 1M :spent 0.004M} (:budget result)))
                (is (fell-back? (:warnings result) "no price is known for test-model; give one under :api :prices"))
                (is (= 1 (count (filter #(str/starts-with? % "Tier :default") (:warnings result))))
                    "said once, not once per file")
                (is (not-any? :warnings (:results result)))))))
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
        (testing "a refusal fails the file with :refused"
          (with-engine dir api-tier api-key
            (fn [_] {:body {"content" [] "stop_reason" "refusal" "stop_details" {"category" "cyber"}}}) {}
            (fn [_ _ _]
              (let [row (get-in (extract {:file ["a.txt"]}) [:results 0])]
                (is (= [:failed :refused "cyber"] [(:status row) (get-in row [:error :kind]) (get-in row [:error :category])]))
                (is (not (contains? row :data)))))))
        (testing "without an API key the turns run through the CLI, and the result names the variable"
          (with-engine dir api-tier nil (fn [_] (claude-ok {"name" "Ada"})) {:status :completed :data {"name" "Ada"}}
            (fn [_ seen cli]
              (let [result (extract {:file ["a.txt"]})]
                (is (empty? @seen))
                (is (= 1 (count @cli)))
                (is (= [] (get-in (first @cli) [:provider-options :tools])))
                (is (= :hermetic (get-in (first @cli) [:context :mode])))
                (is (= :attached (get-in result [:results 0 :hooks])))
                (is (fell-back? (:warnings result) "ANTHROPIC_API_KEY is not set and :api :claude :key-command is not given"))))))
        (testing "a key command that fails, prints nothing or runs too long sends the turns to the CLI"
          (with-redefs [config/key-command-timeout-ms 300]
            (doseq [[command why] [[["/bin/sh" "-c" "echo extract-secret; exit 4"] "exited with status 4"]
                                   [["/bin/sh" "-c" "printf ''"] "printed no key"]
                                   [["/bin/sh" "-c" "echo extract-secret; exec sleep 5"] "did not finish in 300 ms"]]]
              (with-engine dir (assoc-in api-tier [:api :claude :key-command] command) nil
                (fn [_] (claude-ok {"name" "Ada"})) {:status :completed :data {"name" "Ada"}}
                (fn [_ seen cli]
                  (let [result (extract {:file ["a.txt"]})]
                    (is (empty? @seen) (pr-str command))
                    (is (= 1 (count @cli)) (pr-str command))
                    (is (= :accepted (get-in result [:results 0 :status])))
                    (is (fell-back? (:warnings result) (str ":api :claude :key-command " why)) (pr-str (:warnings result)))
                    (is (not (str/includes? (pr-str result) "extract-secret")))))))))
        (testing "--provider that drops the tier's :model runs through the CLI, and the result says so"
          (with-engine dir api-tier api-key (fn [_] (claude-ok {}))
            {:status :completed :data {"name" "Ada"}}
            (fn [_ seen cli]
              (let [result (extract {:file ["a.txt"] :provider :codex :model nil})]
                (is (empty? @seen))
                (is (= 1 (count @cli)))
                (is (nil? (:model (first @cli))))
                (is (fell-back? (:warnings result) "the turn names no :model"))))))
        (testing "a model id that is a CLI alias has no price, and runs through the CLI"
          (with-engine dir (assoc-in api-tier [:tiers :default :model] "sonnet") api-key (fn [_] (claude-ok {}))
            {:status :completed :data {"name" "Ada"}}
            (fn [_ seen cli]
              (let [result (extract {:file ["a.txt"] :model nil})]
                (is (empty? @seen))
                (is (= 1 (count @cli)))
                (is (fell-back? (:warnings result) "no price is known for sonnet"))))))
        (testing "an OpenAI model has no built-in price: without :api :prices a Codex tier runs through the CLI"
          (with-engine dir (assoc-in api-tier [:tiers :default :provider] :codex) api-key (fn [_] (codex-ok {}))
            {:status :completed :data {"name" "Ada"}}
            (fn [_ seen cli]
              (let [result (extract {:file ["a.txt"] :provider :codex :model "gpt-5"})]
                (is (empty? @seen))
                (is (= [:codex "gpt-5"] ((juxt :provider :model) (first @cli))))
                (is (= :accepted (get-in result [:results 0 :status])))
                (is (fell-back? (:warnings result) "no price is known for gpt-5; give one under :api :prices"))))))
        (testing "a tier on the CLI engine runs through the CLI, without a warning"
          (with-engine dir (assoc-in api-tier [:tiers :default :engine] :cli) api-key (fn [_] (claude-ok {})) {:status :completed}
            (fn [_ seen cli]
              (let [result (extract {:file ["a.txt"]})]
                (is (empty? @seen))
                (is (= 1 (count @cli)))
                (is (not (fell-back? (:warnings result) "")))))))
        (testing "a project's .cj/cj.edn cannot turn the API engine on"
          (write! dir ".cj/cj.edn" (pr-str api-tier))
          (try
            (with-engine dir (update api-tier :tiers update :default dissoc :engine) api-key (fn [_] (claude-ok {}))
              {:status :completed}
              (fn [_ seen cli]
                (let [result (extract {:file ["a.txt"]})]
                  (is (empty? @seen))
                  (is (= 1 (count @cli)))
                  (is (not (fell-back? (:warnings result) ""))))))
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
        (testing "without a key the summary runs through the CLI, and :warnings says why"
          (with-engine dir api-tier nil (fn [_] (claude-ok summary)) {:status :completed :data summary}
            (fn [_ seen cli]
              (let [result (run {:provider :claude :model "test-model"} {})]
                (is (empty? @seen))
                (is (= 1 (count @cli)))
                (is (= [:completed summary] [(:status result) (:recall result)]))
                (is (fell-back? (:warnings result) "ANTHROPIC_API_KEY is not set"))))))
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

(defn- findings [k]
  {"findings" [{"claim" (str "Claim " k ".")
                "sources" [{"url" (str "https://example.com/" k) "title" (str "Page " k) "quote" (str "Quote " k)}]}]
   "gaps" [] "caveats" []})

(deftest research-keeps-the-key-out-of-its-durable-journal
  (recipes/load-recipe! (str (skills/source-root) "/recipes/research.clj"))
  (with-directory
    (fn [dir]
      (write! dir "user/cj.edn" (pr-str api-tier))
      (with-api (fn [{:keys [body]}]
                  (let [prompt (get-in body ["messages" 0 "content"])]
                    (if (str/starts-with? prompt "Plan web research")
                      (claude-ok {"sub_questions" ["What is A?" (str "What is B? " api-key)]})
                      (claude-ok {"answer" (str "Both. " api-key) "agreements" [] "conflicts" []
                                  "sources" ["https://example.com/a"] "caveats" [] "confidence" "medium"
                                  api-key {"nested" (str "value " api-key)}}))))
        (fn [server seen]
          (let [cli (atom [])
                result (with-redefs [runs/root (constantly (str dir "/runs"))
                                     skills/config-dir (constantly (io/file dir "user"))
                                     config/api-key-env (fn [p] (when (= :claude p) api-key))
                                     turn/api-endpoint (fn [_] {:url (str (:url server) "/v1") :http local})
                                     clajent.core/run! (fn [request & _]
                                                         (swap! cli conj request)
                                                         {:status :completed :cost-usd 0.1M
                                                          :data (findings (if (str/includes? (:prompt request) "What is A?") "a" "b"))})]
                         (cj! dir "run" "research" "--durable" "is" "x" "fast" "--concurrency" "1" "--no-verify"))
                journal (str/join "\n" (for [f (file-seq (io/file dir "runs")) :when (.isFile f)] (slurp f)))
                out (edn/read-string (:out result))]
            (is (= 2 (count @seen)) "the plan and the synthesis were API calls")
            (is (= 2 (count @cli)) "the branches ran through the CLI")
            (is (= :completed (:status out)))
            (is (= :api (get-in out [:plan :context :mode])))
            (is (= "Both. [redacted]" (get-in out [:answer "answer"])))
            (is (str/includes? journal "[redacted]") "the journal holds the turns' data")
            (is (not (str/includes? journal api-key)) "the journal does not hold the key")
            (is (not (str/includes? (str (:out result) (:err result)) api-key)))
            (is (not-any? #(str/includes? (pr-str %) api-key) @cli) "nor do the branch requests")))))))
