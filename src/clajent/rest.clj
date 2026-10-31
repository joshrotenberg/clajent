(ns clajent.rest
  "One turn as a direct API request instead of through a provider CLI: the
  Anthropic Messages API for :claude and the OpenAI Responses API for :codex.
  The turn has no tools, no system prompt, no session and no local context;
  the prompt carries all it needs, and the reply is text, or data for an
  output schema. run! makes the request through clajent.http/request and
  returns a result shaped like clajent.core/run!'s. price, cost and
  budget-max-tokens price a turn. prices has Claude models only: a caller
  pricing an OpenAI model passes its own entry, with :input, :output and
  :cached-input. Nothing starts on require."
  (:refer-clojure :exclude [run!])
  (:require [clajent.http :as http]
            [clajent.internal.strict-json :as strict-json]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.walk :as walk])
  (:import [java.math BigDecimal RoundingMode]))

(def urls
  "Each provider's endpoint: the Messages API for :claude, the Responses API
  for :codex."
  {:claude "https://api.anthropic.com/v1/messages"
   :codex "https://api.openai.com/v1/responses"})

(def anthropic-version "The anthropic-version header of Messages API requests." "2023-06-01")

(def default-max-tokens "The output tokens a turn may use when the request gives no :max-tokens." 16384)

(def default-timeout-ms "How long run! waits for a reply when the request gives no :timeout-ms." 600000)

(def prices-as-of
  "The date the entries of prices were taken from Anthropic's published
  first-party prices."
  "2026-10-06")

(def prices
  "US dollars per million tokens by Claude model id (see price? for an
  entry's keys), as Anthropic published them on prices-as-of. It has no
  OpenAI models: a caller passes its own table to price for those, with
  :input, :output and :cached-input, and for models this one lacks or
  prices that changed."
  {"claude-fable-5-1" {:input 10M :output 50M}
   "claude-fable-5" {:input 10M :output 50M}
   "claude-opus-5-5" {:input 4M :output 20M}
   "claude-opus-5" {:input 5M :output 25M}
   "claude-opus-4-8" {:input 5M :output 25M}
   "claude-opus-4-7" {:input 5M :output 25M}
   "claude-opus-4-6" {:input 5M :output 25M}
   "claude-sonnet-5-5" {:input 2M :output 10M}
   "claude-sonnet-5" {:input 2M :output 10M}
   "claude-sonnet-4-6" {:input 3M :output 15M}
   "claude-haiku-5-5" {:input 0.1M :output 0.5M :long-context {:above 100000 :input 0.5M :output 2.5M}}
   "claude-haiku-4-5" {:input 1M :output 5M}})

(defn- amount? [x] (and (number? x) (not (ratio? x)) (not (neg? x)) (Double/isFinite (double x))))

(defn price?
  "Whether p is a price entry: {:input :output}, non-negative US dollars per
  million input and output tokens, with optional :cached-input, the price
  of the input tokens a Responses API reply counts as cached
  (:cached-input-tokens; the :input price when not given), and optional
  :long-context {:above N :input :output}, with optional :cached-input, the
  prices of every token of a turn whose prompt has more than N tokens."
  [p]
  (let [rates? (fn [m] (and (amount? (:input m)) (amount? (:output m))
                            (or (not (contains? m :cached-input)) (amount? (:cached-input m)))))
        long (:long-context p)]
    (boolean
     (and (map? p) (every? #{:input :output :cached-input :long-context} (keys p)) (rates? p)
          (or (not (contains? p :long-context))
              (and (map? long) (every? #{:above :input :output :cached-input} (keys long))
                   (pos-int? (:above long)) (rates? long)))))))

(defn price
  "model's entry (see price?) in table (see prices): its entry, else the
  entry of model without a trailing date (-20250929 or -2025-08-07), else
  nil."
  [model table]
  (or (get table model)
      (some->> (re-matches #"(.+?)-(?:\d{8}|\d{4}-\d{2}-\d{2})" (str model)) second (get table))))

(defn- rates
  "price's {:input :output :cached-input} as BigDecimal for a turn whose
  prompt has prompt-tokens tokens: its :long-context prices above their
  :above, else its own."
  [price prompt-tokens]
  (let [long (:long-context price)
        r (if (and long (< (:above long) prompt-tokens)) long price)]
    {:input (bigdec (:input r)) :output (bigdec (:output r))
     :cached-input (bigdec (or (:cached-input r) (:input r)))}))

(defn- plain
  "x without trailing zeros, and never in exponent form."
  [^BigDecimal x]
  (let [x (.stripTrailingZeros x)] (cond-> x (neg? (.scale x)) (.setScale 0))))

(defn cost
  "What usage cost at price (see price?), in US dollars, as a BigDecimal:
  its output tokens at the output price; its input tokens at the input
  price, less the :cached-input-tokens among them (the Responses API's), at
  the :cached-input price; and Claude's cache writes at 1.25 times and cache
  reads at 0.1 times the input price. The prompt is the input tokens and
  Claude's cache tokens, which pick the :long-context prices when it is
  over their :above. nil without usage or price."
  [usage price]
  (when (and usage price)
    (let [n #(bigdec (or (get usage %) 0))
          cached (min (n :cached-input-tokens) (n :input-tokens))
          {:keys [input output cached-input]}
          (rates price (+ (n :input-tokens) (n :cache-creation-input-tokens) (n :cache-read-input-tokens)))]
      (plain (/ (+ (* input (+ (- (n :input-tokens) cached)
                               (* 1.25M (n :cache-creation-input-tokens))
                               (* 0.1M (n :cache-read-input-tokens))))
                   (* cached-input cached)
                   (* output (n :output-tokens)))
                1000000M)))))

(def input-overhead-tokens
  "Tokens input-bound adds for what the API puts around a request's prompt
  and schema, such as the structured output format's instructions."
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
  input-bound input tokens are paid for, at the output price, both at the
  :long-context prices when input-bound is over their :above. nil when that
  is fewer than min-output-tokens (or cap, when it is smaller)."
  [request price budget-usd cap]
  (let [bound (input-bound request)
        {in :input out :output} (rates price bound)
        left (- (bigdec budget-usd) (/ (* in bound) 1000000M))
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
        text? #(and (string? %) (not (str/blank? %)))]
    (when-not (contains? urls provider) (invalid! ":provider is :claude or :codex" :provider))
    (doseq [k [:model :prompt :api-key]]
      (when-not (text? (get request k)) (invalid! (str k " is a nonblank string") k)))
    (when-not (or (nil? output-schema) (map? output-schema)) (invalid! ":output-schema is a JSON Schema map" :output-schema))
    (when-not (or (nil? max-tokens) (pos-int? max-tokens)) (invalid! ":max-tokens is a positive integer" :max-tokens))
    (when-not (or (nil? timeout-ms) (pos-int? timeout-ms)) (invalid! ":timeout-ms is a positive integer" :timeout-ms))
    (when-not (or (nil? price) (price? price))
      (invalid! ":price is a price entry: {:input :output}, non-negative US dollars per million tokens (see price?)" :price))
    (when-not (or (nil? url) (text? url)) (invalid! ":url is a nonblank string" :url))
    (when-not (or (nil? http) (and (map? http) (not-any? #{:url :method :headers :body :max-redirects} (keys http))))
      (invalid! ":http is a map of clajent.http/request options other than :url :method :headers :body :max-redirects" :http))))

(defn- body
  "The request body. Neither has a system prompt, tools, a thinking setting
  or sampling parameters (temperature, top_p, top_k), which some models
  refuse."
  [provider {:keys [model prompt]} schema max-tokens]
  (case provider
    ;; output_config's json_schema format: the reply's text is the JSON.
    :claude (cond-> {"model" model "max_tokens" max-tokens
                     "messages" [{"role" "user" "content" prompt}]}
              schema (assoc "output_config" {"format" {"type" "json_schema" "schema" schema}}))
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

(defn- cut
  "s cut to the 2000 characters of a message a result keeps. run! cuts once
  the key is redacted: a key cut short would no longer match."
  [s]
  (if (< 2000 (count s)) (subs s 0 2000) s))

(defn- error-message [doc fallback]
  (let [m (when (map? doc) (get-in doc ["error" "message"]))]
    (if (and (string? m) (not (str/blank? m))) m fallback)))

(def ^:private error-kinds
  "Error kinds by an error document's error.code (OpenAI) or error.type
  (Anthropic and OpenAI)."
  {"billing_error" :usage-limit "insufficient_quota" :usage-limit
   "invalid_json_schema" :invalid-schema
   "rate_limit_error" :capacity "overloaded_error" :capacity
   "rate_limit_exceeded" :capacity "server_is_overloaded" :capacity})

(def ^:private status-kinds
  "Error kinds by HTTP status, for an error document whose code and type
  are not in error-kinds."
  {402 :usage-limit 429 :capacity 503 :capacity 529 :capacity})

(defn- error-kind
  "The error kind of an HTTP status and error document: by the document's
  error.code, else its error.type (error-kinds), else the status
  (status-kinds), else :provider. :usage-limit is a billing or quota error,
  :invalid-schema a schema the API refused and :capacity a rate limit or
  overload."
  [status doc]
  (let [error (when (map? doc) (get doc "error"))
        error (if (map? error) error {})]
    (or (error-kinds (get error "code")) (error-kinds (get error "type")) (status-kinds status) :provider)))

(defn- auth-message
  "The message of a 401 or 403, in place of the API's: OpenAI's quotes part
  of the key."
  [status]
  (str "HTTP " status ": the API did not accept the key, or the key may not make this request;"
       " the API's message is left out, since it can quote part of the key"))

(defn- texts [blocks kind field]
  (str/join (keep #(when (= kind (get % "type")) (let [t (get % field)] (when (string? t) t))) blocks)))

(def ^:private max-tokens-error
  {:kind :max-tokens :message "The reply used all its max_tokens before it ended"})

(defn- refused
  "The error of a reply the model declined to give: :kind :refused, with
  the provider's :category when it gave one and its explanation in
  :message."
  [category explanation]
  (cond-> {:kind :refused
           :message (if (and (string? explanation) (not (str/blank? explanation)))
                      (str "The model declined the request: " explanation)
                      "The model declined the request")}
    (string? category) (assoc :category category)))

(defn- json-reply
  "The reply text with its JSON as :data, or a :decode error."
  [text]
  (try {:text text :data (strict-json/read-document text)}
       (catch Exception _
         {:text text :error {:kind :decode :message "The reply's text is not one JSON document"}})))

(defn- claude-reply [doc schema?]
  (let [content (get doc "content")
        blocks (filter map? (if (sequential? content) content []))
        text (texts blocks "text" "text")
        stop (get doc "stop_reason")
        details (let [d (get doc "stop_details")] (if (map? d) d {}))]
    (cond
      (= "refusal" stop) {:text text :error (refused (get details "category") (get details "explanation"))}
      (= "max_tokens" stop) {:text text :error max-tokens-error}
      schema? (json-reply text)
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
      refusal {:text text :error (refused nil refusal)}
      (not schema?) {:text text}
      :else (json-reply text))))

(defn- redact
  "x with every occurrence of api-key in every string replaced, map keys
  and nested structured output included, so the key cannot reach a result
  even when a reply repeats it."
  [x api-key]
  (walk/postwalk #(if (string? %) (str/replace % api-key "[redacted]") %) x))

(defn- transport-error [e]
  (let [kind (:kind (ex-data e))]
    {:kind (if (= :timeout kind) :timeout :transport)
     :reason kind
     :message (or (ex-message e) "The request failed")}))

(defn run!
  "Run request as one direct API call, the Messages API for :claude or the
  Responses API for :codex, and return a result shaped like
  clajent.core/run!'s: :status (:completed or :failed), :provider, :model,
  :text (the reply's text; with a schema, the JSON it parsed), :data (the
  structured output, when there was an output schema and the reply had
  it), :usage ({:input-tokens :output-tokens ...}, as the reply counted
  them, or nil), :cost-usd (cost of :usage at :price, nil without either),
  :session nil, :context {:mode :api}, :duration-ms, :http-status once a
  response arrived, and :error when it failed.

  request: :provider, :model, :prompt and :api-key are required. Optional:
  :output-schema, a JSON Schema map: :claude asks for the Messages API's
  json_schema output format (output_config) with it, :codex for a strict
  json_schema text format; either way the reply's text is the JSON.
  :max-tokens (default-max-tokens), :price (see price?), :timeout-ms
  (default-timeout-ms, for the whole call), :url (the provider's urls
  entry) and :http, further clajent.http/request options, such as
  :allow-http? and :allow-private? for a local server. Redirects are not
  followed. There is no system prompt, no tool the model can run, no
  thinking setting and no sampling parameter, and nothing is stored: :codex
  sends store false.

  Error kinds: by the error document's error.code or error.type, else the
  HTTP status: :capacity for a rate limit or overload (rate_limit_error,
  overloaded_error, rate_limit_exceeded, server_is_overloaded; HTTP 429, 503
  or 529); :usage-limit for a billing or quota error (billing_error,
  insufficient_quota; HTTP 402); :invalid-schema for a schema the API
  refused (invalid_json_schema). Then :refused when the model declined to
  answer (Claude's stop_reason refusal, with stop_details' :category, or a
  Responses API refusal); :max-tokens when the reply used all of
  :max-tokens; :decode when the reply's text is not one JSON document for
  the schema; :timeout and :transport when no response arrived (:reason is
  clajent.http's kind); :protocol for a reply that is not what the API
  documents; otherwise :provider. :message is the API's error message when
  it gave one, except for HTTP 401 and 403, whose message is a fixed one.
  The API key never appears in a result: every string holding it, in :data
  and its keys too, has it replaced. Throws :invalid-input for a request it
  cannot make."
  [request]
  (check! request)
  (let [{:keys [provider model api-key price]} request
        begun (System/nanoTime)
        schema (some-> (:output-schema request) json/write-str strict-json/read-document)
        finish (fn [{:keys [text error] :as reply} usage status]
                 (let [result (redact (cond-> {:status (if error :failed :completed) :provider provider :model model
                                               :text (or text "") :usage usage :cost-usd (cost usage price)
                                               :session nil :context {:mode :api}
                                               :duration-ms (quot (- (System/nanoTime) begun) 1000000)}
                                        (contains? reply :data) (assoc :data (:data reply))
                                        error (assoc :error error)
                                        status (assoc :http-status status))
                                      api-key)]
                   ;; Cut after redact, so a key that crosses the limit is redacted whole.
                   (cond-> result
                     (string? (get-in result [:error :message])) (update-in [:error :message] cut))))
        response (try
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
      (finish {:error {:kind (error-kind status doc)
                       :message (if (#{401 403} status) (auth-message status) (error-message doc (str "HTTP " status)))}}
              (when (map? doc) (usage provider doc)) status)
      (not (map? doc)) (finish {:error {:kind :protocol :message "The response is not a JSON object"}} nil status)
      :else (finish ((case provider :claude claude-reply :codex codex-reply) doc (some? schema))
                    (usage provider doc) status))))
