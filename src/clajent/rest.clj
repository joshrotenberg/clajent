(ns clajent.rest
  "One turn as a direct API request instead of through a provider CLI: the
  Anthropic Messages API for :claude and the OpenAI Responses API for :codex.
  The turn has no tools, no system prompt, no session and no local context;
  the prompt carries all it needs, and the reply is text, or data for an
  output schema. run! makes the request through clajent.http/request and
  returns a result shaped like clajent.core/run!'s. price, cost and
  budget-max-tokens price a turn. Nothing starts on require."
  (:refer-clojure :exclude [run!])
  (:require [clajent.http :as http]
            [clajent.internal.strict-json :as strict-json]
            [clojure.data.json :as json]
            [clojure.string :as str])
  (:import [java.math BigDecimal RoundingMode]))

(def urls
  "Each provider's endpoint: the Messages API for :claude, the Responses API
  for :codex."
  {:claude "https://api.anthropic.com/v1/messages"
   :codex "https://api.openai.com/v1/responses"})

(def anthropic-version "The anthropic-version header of Messages API requests." "2023-06-01")

(def default-max-tokens "The output tokens a turn may use when the request gives no :max-tokens." 16384)

(def default-timeout-ms "How long run! waits for a reply when the request gives no :timeout-ms." 600000)

(def output-tool
  "The one tool a Messages API request with an output schema forces the
  model to call, the Messages API's structured output: its input is the
  data, and the tool never runs."
  "structured_output")

(def prices
  "US dollars per million input and output tokens, {:input :output}, by
  model id, as the providers published them when this table was written.
  A caller passes its own table to price for models this one lacks or
  prices that changed."
  {"claude-opus-4-5" {:input 5M :output 25M}
   "claude-opus-4-1" {:input 15M :output 75M}
   "claude-sonnet-4-5" {:input 3M :output 15M}
   "claude-sonnet-4" {:input 3M :output 15M}
   "claude-haiku-4-5" {:input 1M :output 5M}
   "gpt-5" {:input 1.25M :output 10M}
   "gpt-5-mini" {:input 0.25M :output 2M}
   "gpt-5-nano" {:input 0.05M :output 0.4M}})

(defn price
  "model's {:input :output} in table (see prices): its entry, else the entry
  of model without a trailing date (-20250929 or -2025-08-07), else nil."
  [model table]
  (or (get table model)
      (some->> (re-matches #"(.+?)-(?:\d{8}|\d{4}-\d{2}-\d{2})" (str model)) second (get table))))

(defn- plain
  "x without trailing zeros, and never in exponent form."
  [^BigDecimal x]
  (let [x (.stripTrailingZeros x)] (cond-> x (neg? (.scale x)) (.setScale 0))))

(defn cost
  "What usage cost at price, in US dollars, as a BigDecimal: its input and
  output tokens at their prices, and Claude's cache writes at 1.25 times and
  cache reads at 0.1 times the input price. nil without usage or price."
  [usage price]
  (when (and usage price)
    (let [n #(bigdec (or (get usage %) 0))
          in (bigdec (:input price))
          out (bigdec (:output price))]
      (plain (/ (+ (* in (+ (n :input-tokens)
                            (* 1.25M (n :cache-creation-input-tokens))
                            (* 0.1M (n :cache-read-input-tokens))))
                   (* out (n :output-tokens)))
                1000000M)))))

(def input-overhead-tokens
  "Tokens input-bound adds for what the API puts around a request's prompt
  and schema, such as the forced tool's definition."
  1024)

(def min-output-tokens
  "The fewest output tokens budget-max-tokens gives a turn; a budget that
  cannot pay for that many gives none."
  1024)

(defn- utf8-bytes [^String s] (alength (.getBytes s "UTF-8")))

(defn input-bound
  "The most input tokens request (:prompt and optional :output-schema) can
  count, on the assumption that no token is shorter than one byte: the UTF-8
  bytes of its prompt and of its schema as JSON, and input-overhead-tokens."
  [{:keys [prompt output-schema]}]
  (+ input-overhead-tokens (utf8-bytes prompt) (if output-schema (utf8-bytes (json/write-str output-schema)) 0)))

(defn budget-max-tokens
  "The most output tokens, at most cap, that request can be given so that it
  cannot cost more than budget-usd at price: what budget-usd leaves once
  input-bound input tokens are paid for, at the output price. nil when that
  is fewer than min-output-tokens (or cap, when it is smaller)."
  [request price budget-usd cap]
  (let [in (bigdec (:input price))
        out (bigdec (:output price))
        left (- (bigdec budget-usd) (/ (* in (input-bound request)) 1000000M))
        n (cond (neg? left) 0
                (zero? out) cap
                :else (let [q (.divide ^BigDecimal (* left 1000000M) out 0 RoundingMode/FLOOR)]
                        (if (< (bigdec cap) q) cap (.longValue q))))]
    (when (<= (min min-output-tokens cap) n) n)))

;;;; Request

(def ^:private request-keys
  #{:provider :model :prompt :output-schema :max-tokens :api-key :price :timeout-ms :url :http})

(defn- invalid! [message argument]
  (throw (ex-info message {:kind :invalid-input :argument argument})))

(defn- check! [request]
  (when-not (map? request) (invalid! "A request is a map" :request))
  (when-let [unknown (seq (remove request-keys (keys request)))]
    (invalid! (str "Unknown request keys: " (str/join " " (sort (map pr-str unknown)))) :request))
  (let [{:keys [provider output-schema max-tokens price timeout-ms url http]} request
        text? #(and (string? %) (not (str/blank? %)))
        amount? #(and (number? %) (not (ratio? %)) (not (neg? %)) (Double/isFinite (double %)))]
    (when-not (contains? urls provider) (invalid! ":provider is :claude or :codex" :provider))
    (doseq [k [:model :prompt :api-key]]
      (when-not (text? (get request k)) (invalid! (str k " is a nonblank string") k)))
    (when-not (or (nil? output-schema) (map? output-schema)) (invalid! ":output-schema is a JSON Schema map" :output-schema))
    (when-not (or (nil? max-tokens) (pos-int? max-tokens)) (invalid! ":max-tokens is a positive integer" :max-tokens))
    (when-not (or (nil? timeout-ms) (pos-int? timeout-ms)) (invalid! ":timeout-ms is a positive integer" :timeout-ms))
    (when-not (or (nil? price) (and (map? price) (amount? (:input price)) (amount? (:output price))))
      (invalid! ":price is {:input :output}, non-negative US dollars per million tokens" :price))
    (when-not (or (nil? url) (text? url)) (invalid! ":url is a nonblank string" :url))
    (when-not (or (nil? http) (and (map? http) (not-any? #{:url :method :headers :body :max-redirects} (keys http))))
      (invalid! ":http is a map of clajent.http/request options other than :url :method :headers :body :max-redirects" :http))))

(defn- body [provider {:keys [model prompt]} schema max-tokens]
  (case provider
    :claude (cond-> {"model" model "max_tokens" max-tokens
                     "messages" [{"role" "user" "content" prompt}]}
              schema (assoc "tools" [{"name" output-tool
                                      "description" "Give the answer as this tool's input."
                                      "input_schema" schema}]
                            "tool_choice" {"type" "tool" "name" output-tool}))
    ;; store false: the response is not kept for later retrieval.
    :codex (cond-> {"model" model "input" prompt "max_output_tokens" max-tokens "store" false}
             schema (assoc "text" {"format" {"type" "json_schema" "name" "output" "schema" schema "strict" true}}))))

(defn- headers [provider api-key]
  (case provider
    :claude {"x-api-key" api-key "anthropic-version" anthropic-version "content-type" "application/json"}
    :codex {"authorization" (str "Bearer " api-key) "content-type" "application/json"}))

;;;; Reply

(def ^:private usage-paths
  {:claude [[["input_tokens"] :input-tokens] [["output_tokens"] :output-tokens]
            [["cache_creation_input_tokens"] :cache-creation-input-tokens]
            [["cache_read_input_tokens"] :cache-read-input-tokens]]
   :codex [[["input_tokens"] :input-tokens] [["output_tokens"] :output-tokens]
           [["input_tokens_details" "cached_tokens"] :cached-input-tokens]
           [["output_tokens_details" "reasoning_tokens"] :reasoning-output-tokens]]})

(defn- usage [provider doc]
  (let [u (get doc "usage")]
    (when (map? u)
      (not-empty (into {} (for [[path k] (usage-paths provider)
                                :let [v (get-in u path)]
                                :when (nat-int? v)]
                            [k v]))))))

(defn- cut [s] (if (< 2000 (count s)) (subs s 0 2000) s))

(defn- error-message [doc fallback]
  (let [m (when (map? doc) (get-in doc ["error" "message"]))]
    (if (and (string? m) (not (str/blank? m))) (cut m) fallback)))

(defn- error-kind
  "The error kind of an HTTP status and error document: :usage-limit for a
  billing or quota error, :invalid-schema for a schema the API refused,
  :capacity for a rate limit or overload, else :provider."
  [status doc]
  (let [error (when (map? doc) (get doc "error"))
        error (if (map? error) error {})
        type (get error "type")
        code (get error "code")]
    (cond
      (or (= 402 status) (= "billing_error" type) (some #{"insufficient_quota"} [type code])) :usage-limit
      (= "invalid_json_schema" code) :invalid-schema
      (or (#{429 503 529} status) (#{"rate_limit_error" "overloaded_error"} type)
          (#{"rate_limit_exceeded" "server_is_overloaded"} code)) :capacity
      :else :provider)))

(defn- texts [blocks kind field]
  (str/join (keep #(when (= kind (get % "type")) (let [t (get % field)] (when (string? t) t))) blocks)))

(def ^:private max-tokens-error
  {:kind :max-tokens :message "The reply used all its max_tokens before it ended"})

(defn- claude-reply [doc schema?]
  (let [content (get doc "content")
        blocks (filter map? (if (sequential? content) content []))
        text (texts blocks "text" "text")
        tool (first (filter #(and (= "tool_use" (get % "type")) (= output-tool (get % "name"))) blocks))
        stop (get doc "stop_reason")]
    (cond
      (= "max_tokens" stop) {:text text :error max-tokens-error}
      (= "refusal" stop) {:text text :error {:kind :provider :message "The model declined the request (stop_reason refusal)"}}
      (and schema? (not (map? (get tool "input"))))
      {:text text :error {:kind :decode :message "The reply has no structured output"}}
      schema? {:text text :data (get tool "input")}
      :else {:text text})))

(defn- codex-reply [doc schema?]
  (let [output (get doc "output")
        parts (for [item (if (sequential? output) output [])
                    :when (and (map? item) (= "message" (get item "type")))
                    :let [content (get item "content")]
                    part (if (sequential? content) content [])
                    :when (map? part)]
                part)
        text (texts parts "output_text" "text")
        refusal (some #(when (= "refusal" (get % "type")) (str (get % "refusal"))) parts)
        status (get doc "status")
        reason (get-in doc ["incomplete_details" "reason"])]
    (cond
      (= "failed" status) {:text text :error {:kind (error-kind 200 doc) :message (error-message doc "The response failed")}}
      (and (= "incomplete" status) (= "max_output_tokens" reason)) {:text text :error max-tokens-error}
      (= "incomplete" status)
      {:text text :error {:kind :provider :message (str "The response is incomplete" (when (string? reason) (str ": " reason)))}}
      (not= "completed" status)
      {:text text :error {:kind :protocol :message (str "The response's status is " (pr-str status) ", not \"completed\"")}}
      refusal {:text text :error {:kind :provider :message (cut (str "The model declined the request: " refusal))}}
      (not schema?) {:text text}
      :else (try {:text text :data (strict-json/read-document text)}
                 (catch Exception _
                   {:text text :error {:kind :decode :message "The reply's text is not one JSON document"}})))))

(defn- redact
  "s with every occurrence of api-key replaced, so the key cannot reach a
  result even when a reply repeats it."
  [s api-key]
  (when (string? s) (str/replace s api-key "[redacted]")))

(defn- transport-error [e]
  (let [kind (:kind (ex-data e))]
    {:kind (if (= :timeout kind) :timeout :transport)
     :reason kind
     :message (or (ex-message e) "The request failed")}))

(defn run!
  "Run request as one direct API call, the Messages API for :claude or the
  Responses API for :codex, and return a result shaped like
  clajent.core/run!'s: :status (:completed or :failed), :provider, :model,
  :text (the reply's text; for :codex with a schema, the JSON it parsed),
  :data (the structured output, when there was an output schema and the
  reply had it), :usage ({:input-tokens :output-tokens ...}, as the reply
  counted them, or nil), :cost-usd (cost of :usage at :price, nil without
  either), :session nil, :context {:mode :api}, :duration-ms, :http-status
  once a response arrived, and :error when it failed.

  request: :provider, :model, :prompt and :api-key are required. Optional:
  :output-schema, a JSON Schema map: :claude forces one call of output-tool
  with it as the input schema, so its root must have type object, else the
  turn fails with :invalid-schema without a request; :codex asks for a
  strict json_schema text format. :max-tokens (default-max-tokens), :price
  ({:input :output}, US dollars per million tokens), :timeout-ms
  (default-timeout-ms, for the whole call), :url (the provider's urls
  entry) and :http, further clajent.http/request options, such as
  :allow-http? and :allow-private? for a local server. Redirects are not
  followed. There is no system prompt, no tool the model can run, and
  nothing is stored: :codex sends store false.

  Error kinds: :capacity for a rate limit or overload (HTTP 429, 503 or 529,
  rate_limit_error, overloaded_error); :usage-limit for a billing or quota
  error (HTTP 402, billing_error, insufficient_quota); :invalid-schema for a
  schema the API refused (invalid_json_schema); :max-tokens when the reply
  used all of :max-tokens; :decode when it has no structured output for the
  schema; :timeout and :transport when no response arrived (:reason is
  clajent.http's kind); :protocol for a reply that is not what the API
  documents; otherwise :provider. :message is the API's error message when
  it gave one. The API key never appears in a result: any text holding it
  has it replaced. Throws :invalid-input for a request it cannot make."
  [request]
  (check! request)
  (let [{:keys [provider model api-key price]} request
        begun (System/nanoTime)
        schema (some-> (:output-schema request) json/write-str strict-json/read-document)
        finish (fn [{:keys [text error] :as reply} usage status]
                 (cond-> {:status (if error :failed :completed) :provider provider :model model
                          :text (or (redact text api-key) "") :usage usage :cost-usd (cost usage price)
                          :session nil :context {:mode :api}
                          :duration-ms (quot (- (System/nanoTime) begun) 1000000)}
                   (contains? reply :data) (assoc :data (:data reply))
                   error (assoc :error (update error :message redact api-key))
                   status (assoc :http-status status)))]
    (if (and schema (= :claude provider) (not= "object" (get schema "type")))
      (finish {:error {:kind :invalid-schema
                       :message "The Messages API takes an output schema whose root has type object"}}
              nil nil)
      (let [response (try
                       (http/request (merge (:http request)
                                            {:url (or (:url request) (urls provider)) :method :post
                                             :headers (headers provider api-key)
                                             :body (json/write-str (body provider request schema
                                                                         (or (:max-tokens request) default-max-tokens)))
                                             :timeout-ms (or (:timeout-ms request) default-timeout-ms)
                                             :max-redirects 0}))
                       (catch clojure.lang.ExceptionInfo e
                         (if (= :invalid-input (:kind (ex-data e))) (throw e) {::error (transport-error e)})))
            status (:status response)
            doc (when-not (::error response)
                  (try (strict-json/read-document (:body response)) (catch Exception _ nil)))]
        (cond
          (::error response) (finish {:error (::error response)} nil nil)
          (not (<= 200 status 299))
          (finish {:error {:kind (error-kind status doc) :message (error-message doc (str "HTTP " status))}}
                  (when (map? doc) (usage provider doc)) status)
          (not (map? doc)) (finish {:error {:kind :protocol :message "The response is not a JSON object"}} nil status)
          :else (finish ((case provider :claude claude-reply :codex codex-reply) doc (some? schema))
                        (usage provider doc) status))))))
