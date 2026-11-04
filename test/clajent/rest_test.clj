(ns clajent.rest-test
  "clajent.rest against a local HTTP double. No test reaches a real API.
  with-api, claude-ok, codex-ok, api-key and local are shared with the cj
  tests of recipe turns that run as direct API calls."
  (:require [clajent.core]
            [clajent.http :as http]
            [clajent.rest :as rest]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def api-key "sk-test-not-a-real-key-0123456789")

;; The double listens on 127.0.0.1 over plain HTTP.
(def local {:allow-http? true :allow-private? true})

(defn with-api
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

(defn claude-ok
  "A Messages API reply whose text is data as JSON, as the json_schema
  output format gives it."
  ([data] (claude-ok data {"input_tokens" 1000 "output_tokens" 200}))
  ([data usage]
   {:body {"id" "msg_1" "type" "message" "role" "assistant"
           "content" [{"type" "text" "text" (json/write-str data)}]
           "stop_reason" "end_turn" "usage" usage}}))

(defn codex-ok [data]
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
