(ns clajent.internal.request
  "Internal request validation and side-effect-free CLI invocation descriptions."
  (:require [clajent.internal.claude-options :as claude-options]
            [clajent.internal.codex-id :as codex-id]
            [clajent.internal.codex-options :as codex-options]
            [clajent.internal.data :as data]
            [clajent.internal.hermetic :as hermetic]
            [clojure.data.json :as json]
            [clojure.string :as str]))

(def ^:private common-keys
  #{:provider :prompt :cwd :model :session :output-schema :timeout-ms :idle-timeout-ms
    :provider-options :metadata :context})
(def ^:private execution-keys #{:binary :on-event :retain-events :interrupt-grace-ms :frame-limit-bytes
                                :track-descendants? :extra-env})
(def frame-limit-min 1024)
(def frame-limit-max (* 256 1024 1024))
(def retain-events-max 10000)
(def interrupt-grace-max-ms 60000)
(def ^:private provider-keys
  {:claude claude-options/option-keys
   :codex codex-options/option-keys})

(defn- invalid! [message data]
  (throw (ex-info message (assoc data :kind :invalid-input))))

(defn- unsupported! [message data]
  (throw (ex-info message (assoc data :kind :unsupported-configuration))))

(def edn-data? data/edn-data?)
(def json-data? data/json-data?)

(defn- plain-map! [x path]
  (when-not (and (map? x) (not (record? x)))
    (invalid! "Expected an ordinary map" {:path path})))

(defn- known-keys! [m allowed path native?]
  (when-let [unknown (seq (remove allowed (keys m)))]
    ((if native? unsupported! invalid!)
     "Unknown or unsupported option keys"
     {:path path :keys (vec unknown)})))

(defn- nonblank! [x path]
  (when-not (and (string? x) (not (str/blank? x))
                 (not (str/includes? x "\u0000")))
    (invalid! "Expected a nonblank string without NUL characters" {:path path})))

(defn- option-value! [x path]
  (nonblank! x path)
  (when (str/starts-with? x "-")
    (invalid! "Option values and session ids must not begin with '-'" {:path path})))

(defn- exact-codex-session! [id]
  ;; Native resume can start fresh when a thread-name lookup finds no match.
  ;; UUID syntax selects the exact-id path without that fallback.
  (when-not (codex-id/uuid-string? id)
    (invalid! "Codex continuation requires a canonical hyphenated UUID string; session names are unsupported because native name lookup can fall back to a fresh session"
              {:path [:session :id] :reason :exact-session-required})))

(defn- positive-integer! [x path]
  (when-not (and (integer? x) (pos? x) (<= x Long/MAX_VALUE))
    (invalid! "Expected a positive integer within signed 64-bit range" {:path path})))

(defn- keyword-text [x]
  (if (keyword? x) (subs (str x) 1) x))

(defn output-schema
  "The request's :output-schema with keyword object keys and keyword values
  written as strings: :type becomes \"type\", :a/b becomes \"a/b\". Other
  values are unchanged, so the result still needs the JSON check. Throws
  :invalid-input when two keys of one object become the same string."
  [schema]
  (cond
    (keyword? schema) (keyword-text schema)
    (and (map? schema) (not (record? schema)))
    (reduce-kv (fn [m k v]
                 (let [k (keyword-text k)]
                   (when (contains? m k)
                     (invalid! "output-schema has two keys that are the same string"
                               {:path [:output-schema] :key k}))
                   (assoc m k (output-schema v))))
               {} schema)
    (vector? schema) (mapv output-schema schema)
    :else schema))

(defn validate-data
  "Validate request/options data without filesystem access or provider launch.
  Optional keys must be omitted, rather than present with nil. Returns request."
  ([request] (validate-data request {}))
  ([request execution-options] (validate-data request execution-options false))
  ([request execution-options prepared?]
   (plain-map! request [])
   (plain-map! execution-options [:execution-options])
   (known-keys! request common-keys [] false)
   (known-keys! execution-options execution-keys [:execution-options] false)
   (when-not (keyword? (:provider request))
     (invalid! "An explicit provider keyword is required" {:path [:provider]}))
   (when-not (contains? provider-keys (:provider request))
     (unsupported! "Unsupported provider" {:path [:provider] :provider (:provider request)}))
   (nonblank! (:prompt request) [:prompt])
   (when (nil? (:cwd request))
     (invalid! ":cwd is required: an absolute directory" {:path [:cwd]}))
   (nonblank! (:cwd request) [:cwd])
   (when-not (.isAbsolute (java.io.File. ^String (:cwd request)))
     (invalid! "cwd must be an absolute directory path" {:path [:cwd]}))
   (when (contains? request :model)
     (option-value! (:model request) [:model]))
   (when (contains? request :timeout-ms)
     (positive-integer! (:timeout-ms request) [:timeout-ms]))
   ;; Only provider events on stdout reset the idle clock; stderr output does not.
   (when (contains? request :idle-timeout-ms)
     (let [x (:idle-timeout-ms request)]
       (when-not (and (integer? x) (pos? x) (<= x Long/MAX_VALUE))
         (invalid! (str "Expected a positive integer within signed 64-bit range. "
                        "Only provider events on stdout count toward idle time; stderr output does not")
                   {:path [:idle-timeout-ms]}))))
   (when (contains? request :session)
     (let [session (:session request)]
       (plain-map! session [:session])
       (known-keys! session #{:provider :id} [:session] false)
       (when-not (= (:provider request) (:provider session))
         (invalid! "A session must identify the requested provider"
                   {:path [:session :provider] :provider (:provider request)}))
       (if (and (= :codex (:provider request)) (not prepared?))
         (exact-codex-session! (:id session))
         (option-value! (:id session) [:session :id]))))
   (when (contains? request :output-schema)
     (let [schema (output-schema (:output-schema request))]
       (when-not (and (or (map? schema) (boolean? schema)) (json-data? schema))
         (invalid! "output-schema must be a JSON object or boolean; object keys must be strings or keywords"
                   {:path [:output-schema]}))))
   (when (contains? request :context)
     (hermetic/validate! (:context request)))
   (when (contains? request :metadata)
     (plain-map! (:metadata request) [:metadata])
     (when-not (edn-data? (:metadata request))
       (invalid! "metadata must contain ordinary EDN data" {:path [:metadata]})))
   (when (contains? execution-options :binary)
     (nonblank! (:binary execution-options) [:execution-options :binary]))
   (when (and (contains? execution-options :track-descendants?)
              (not (boolean? (:track-descendants? execution-options))))
     (invalid! "track-descendants? must be a boolean" {:path [:execution-options :track-descendants?]}))
   (when (contains? execution-options :on-event)
     (when-not (fn? (:on-event execution-options))
       (invalid! "on-event must be a function" {:path [:execution-options :on-event]})))
   (when (contains? execution-options :retain-events)
     (let [n (:retain-events execution-options)]
       (when-not (and (integer? n) (<= 1 n retain-events-max))
         (invalid! (str "retain-events must be an integer from 1 to " retain-events-max)
                   {:path [:execution-options :retain-events]}))))
   (when (contains? execution-options :interrupt-grace-ms)
     (let [n (:interrupt-grace-ms execution-options)]
       (when-not (and (integer? n) (<= 0 n interrupt-grace-max-ms))
         (invalid! (str "interrupt-grace-ms must be an integer from 0 to " interrupt-grace-max-ms)
                   {:path [:execution-options :interrupt-grace-ms]}))))
   (when (contains? execution-options :frame-limit-bytes)
     (let [n (:frame-limit-bytes execution-options)]
       (when-not (and (integer? n) (<= frame-limit-min n frame-limit-max))
         (invalid! (str "frame-limit-bytes must be an integer from " frame-limit-min " to " frame-limit-max)
                   {:path [:execution-options :frame-limit-bytes]}))))
   (when (contains? execution-options :extra-env)
     (let [env (:extra-env execution-options)]
       (plain-map! env [:execution-options :extra-env])
       (when-not (every? (fn [[k v]] (and (string? k) (seq k) (not (str/includes? k "="))
                                          (not (str/includes? k "\u0000"))
                                          (string? v) (not (str/includes? v "\u0000")))) env)
         (invalid! "extra-env entries must be variable names and string values without NUL"
                   {:path [:execution-options :extra-env]}))
       (when (= :hermetic (get-in request [:context :mode]))
         (unsupported! "A hermetic turn chooses its own environment; extra-env is for ambient turns"
                       {:path [:execution-options :extra-env]}))))
   (when (contains? request :provider-options)
     (let [options (:provider-options request)]
       (plain-map! options [:provider-options])
       (when-let [conflicts (seq (filter (into common-keys #{:resume :json-schema})
                                        (keys options)))]
         (unsupported! "Common settings cannot be duplicated inside provider-options"
                       {:path [:provider-options] :keys (vec conflicts)
                        :reason :conflicting-option}))
       (known-keys! options (provider-keys (:provider request)) [:provider-options] true)
       (case (:provider request)
         :claude (claude-options/validate options request)
         :codex (codex-options/validate options request))))
   request))

(defn validate
  "Validate data and check that explicit cwd currently names a directory."
  ([request] (validate request {}))
  ([request execution-options] (validate request execution-options false))
  ([request execution-options prepared?]
   (validate-data request execution-options prepared?)
   (when-not (.isDirectory (java.io.File. ^String (:cwd request)))
     (invalid! "cwd must name an existing directory" {:path [:cwd] :cwd (:cwd request)}))
   request))

(defn plan
  "Describe an invocation. Does not launch a process or create temporary files.
  A :context request reads its house rules and instruction files; a hermetic
  one adds :env (the variable names the child keeps from this process) and, for
  Codex, :codex-home (the home to generate at launch). A hermetic Claude turn's
  appended system prompt is a :context-prompt artifact, a file at launch."
  ([request] (plan request {}))
  ([request execution-options] (plan request execution-options nil))
  ([request execution-options launch]
   (validate request execution-options (some? launch))
   (let [{:keys [provider model session]} request
         schema (output-schema (:output-schema request))
         prepared (hermetic/prepare request (System/getenv))
         raw-options (or (:provider-options request) {})
         context-prompt (when (and (:env prepared) (= provider :claude))
                          (hermetic/claude-prompt raw-options prepared))
         provider-options (hermetic/provider-options provider raw-options prepared
                                                     hermetic/context-prompt-placeholder)
         schema? (contains? request :output-schema)
         last-placeholder "{clajent:last-message}"
         schema-placeholder "{clajent:output-schema}"
         fork-from (:fork-from provider-options)
         argv (or (:argv launch)
                  (case provider
                    :claude
                    (into (cond-> ["--print" "--output-format" "stream-json" "--verbose"]
                            model (into ["--model" model])
                            session (into ["--resume" (:id session)])
                            schema? (into ["--json-schema" (json/write-str schema)]))
                          (claude-options/argv provider-options request))
                    :codex
                    (cond-> (into (cond-> (into ["exec"]
                                              (codex-options/parent-argv provider-options request))
                                    session (conj "resume")
                                    fork-from (conj "fork"))
                                  ["--json" "--output-last-message" last-placeholder])
                      model (into ["--model" model])
                      true (into (codex-options/argv provider-options request))
                      schema? (into ["--output-schema" schema-placeholder])
                      ;; Fresh --image is variadic. End option parsing explicitly so
                      ;; it cannot consume the stdin marker as another image path.
                      (seq (:images provider-options)) (conj "--")
                      session (conj (:id session))
                      fork-from (conj fork-from)
                      true (conj "-"))))
         artifacts (cond-> []
                     (= provider :codex)
                     (conj {:id :last-message :placeholder last-placeholder})
                     (and (= provider :codex) schema?)
                     (conj {:id :output-schema :placeholder schema-placeholder
                            :content (json/write-str schema)})
                     context-prompt
                     (conj {:id :context-prompt :placeholder hermetic/context-prompt-placeholder
                            :file hermetic/prompt-file-name :content context-prompt}))]
     (cond-> {:provider provider
              :executable (or (:binary execution-options) (name provider))
              :argv argv :cwd (:cwd request) :stdin (:prompt request) :artifacts artifacts}
       launch (assoc :env (vec (sort (keys (:env launch)))))
       (seq (:extra-env execution-options)) (assoc :extra-env (vec (sort (keys (:extra-env execution-options)))))
       prepared (assoc :context (:report prepared))
       (:env prepared) (assoc :env (:env prepared))
       (and (:env prepared) (= :codex provider)) (assoc :codex-home (:codex-home prepared))))))

(def artifact-flags
  {:last-message "--output-last-message"
   :output-schema "--output-schema"
   :context-prompt "--append-system-prompt-file"})

(defn- argument? [arg]
  (and (string? arg) (not (str/includes? arg "\u0000"))))

(defn plan-prepared
  "Plan a caller-vetted provider argv and exact environment. The public plan
  holds the environment names and the artifact placeholders; process/start!
  receives the private environment values separately."
  [request launch options]
  (plain-map! launch [:launch])
  (known-keys! launch #{:argv :env} [:launch] false)
  (let [{:keys [argv env]} launch]
    (when-not (and (vector? argv) (seq argv) (every? argument? argv))
      (invalid! "Prepared argv must be a nonempty vector of strings without NUL" {:path [:launch :argv]}))
    (plain-map! env [:launch :env])
    (when-not (every? (fn [[k v]] (and (argument? k) (seq k) (not (str/includes? k "="))
                                       (argument? v))) env)
      (invalid! "Invalid entry in the prepared child environment" {:path [:launch :env]}))
    (when (= :hermetic (get-in request [:context :mode]))
      (unsupported! "A prepared invocation supplies its own argv and environment"
                    {:path [:context] :reason :conflicting-option}))
    (let [p (plan request options launch)]
      (doseq [{:keys [id placeholder]} (:artifacts p)]
        (let [flag (get artifact-flags id)
              supplied (keep-indexed (fn [i arg] (when (= flag arg) (get argv (inc i) ::missing))) argv)]
          (when-not (= [placeholder] supplied)
            (invalid! (str "Prepared argv requires exactly one " flag " with its artifact placeholder")
                      {:path [:launch :argv] :artifact id}))))
      p)))

(defn native-request
  "Translate provider-native options into a common request.
  This validates data only; execution performs the cwd existence check."
  [provider native-options]
  (when-not (contains? provider-keys provider)
    (unsupported! "Unsupported provider" {:provider provider}))
  (plain-map! native-options [:native-options])
  (let [shared #{:prompt :cwd :model :resume :timeout-ms :idle-timeout-ms :metadata}
        schema-key (case provider :claude :json-schema :codex :output-schema)
        allowed (conj (into shared (provider-keys provider)) schema-key)]
    (known-keys! native-options allowed [:native-options] true)
    (let [request (cond-> (assoc (select-keys native-options (disj shared :resume))
                                :provider provider
                                :provider-options (select-keys native-options (provider-keys provider)))
                    (contains? native-options :resume)
                    (assoc :session {:provider provider :id (:resume native-options)})
                    (contains? native-options schema-key)
                    (assoc :output-schema (get native-options schema-key)))]
      (validate-data request {})
      request)))
