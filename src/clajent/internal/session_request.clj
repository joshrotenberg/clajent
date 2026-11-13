(ns clajent.internal.session-request
  "Pure first managed-session envelope/plan slice; no open, initialize or ready claim."
  (:require [clajent.internal.claude-duplex :as claude]
            [clajent.internal.codex-thread :as codex-thread]
            [clajent.internal.codex-initialize :as initialize]
            [clajent.internal.hermetic :as hermetic]
            [clajent.internal.session-data :as data]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defn plain-map? [x] (and (map? x) (not (record? x))))
(defn binary? [x]
  (and (string? x) (not (str/blank? x)) (not (str/includes? x "\u0000"))))
(defn cwd? [x]
  (and (string? x) (not (str/blank? x)) (not (str/includes? x "\u0000"))
       (.isAbsolute (io/file x))))
(defn context? [x]
  (try (hermetic/validate! x) true (catch clojure.lang.ExceptionInfo _ false)))
(def ^:private initialization-fields
  [[:params true plain-map? [:fn plain-map?]]
   [:timeout-ms true initialize/timeout? [:fn initialize/timeout?]]])
(defn- shape? [fields x]
  (and (plain-map? x)
       (every? (set (map first fields)) (keys x))
       (every? (fn [[key required? valid?]]
                 (if (contains? x key) (valid? (get x key)) (not required?))) fields)))
(defn- shape-schema [fields]
  [:and [:fn plain-map?]
   (into [:map {:closed true}]
         (map (fn [[key required? _ schema]]
                [key {:optional (not required?)} schema]) fields))])
(def ^:private fields
  [[:provider true #(contains? #{:claude :codex} %) [:enum :claude :codex]]
   [:cwd true cwd? [:fn cwd?]]
   [:binary false binary? [:fn binary?]]
   [:thread-timeout-ms false initialize/timeout? [:fn initialize/timeout?]]
   [:provider-options false plain-map? [:fn plain-map?]]
   [:context false context? [:fn context?]]
   [:side-overflow false #(contains? #{:fail :drop} %) [:enum :fail :drop]]
   [:follow-up-limit false data/follow-up-limit? [:fn data/follow-up-limit?]]
   [:initialization false #(shape? initialization-fields %) (shape-schema initialization-fields)]])
(def envelope-schema
  "Optional Malli shape data from the same descriptors; native semantics stay separate."
  (shape-schema fields))

(defn- invalid! [path reason]
  (throw (ex-info "Invalid managed-session opening request"
                  {:kind :invalid-input :path path :reason reason})))
(defn- validate-fields! [fields value prefix]
  (when-not (plain-map? value) (invalid! prefix :not-a-map))
  (when-not (every? (set (map first fields)) (keys value))
    (invalid! prefix :unsupported-option))
  (doseq [[key required? valid?] fields]
    (cond
      (and required? (not (contains? value key))) (invalid! (conj prefix key) :missing-value)
      (and (contains? value key) (not (valid? (get value key))))
      (if (= key :initialization)
        (validate-fields! initialization-fields (get value key) [:initialization])
        (invalid! (conj prefix key) :invalid-value))))
  value)
(defn validate-envelope!
  "Closed opening shape with optional explicit initialization params/wait.
  Preserve original data; lexical cwd only, no filesystem probe."
  [request]
  (validate-fields! fields request []))
(defn- initialization-plan [provider intent]
  (when-not (= provider :codex) (invalid! [:initialization] :unsupported-provider-option))
  (try
    (initialize/validate! (:params intent) (:timeout-ms intent))
    (catch clojure.lang.ExceptionInfo e
      (invalid! [:initialization :params] (or (:reason (ex-data e)) :invalid-native-options))))
  (assoc intent :stage :initialize))
(defn- safe-native-path [path]
  (into [:provider-options]
        (map #(if (and (keyword? %) (<= (count (str %)) 80)) %
                  (if (and (integer? %) (<= 0 % Integer/MAX_VALUE)) % :unknown-key)))
        (take 6 path)))
(defn- native-plan [provider cwd options]
  (when (some #(contains? options %) [:binary :cwd :argv])
    (invalid! [:provider-options] :owned-option))
  (try
    (case provider
      :claude {:stage :launch :argv (claude/argv options)}
      :codex {:stage :thread-start :params (codex-thread/params (assoc options :cwd cwd))})
    (catch clojure.lang.ExceptionInfo e
      (throw (ex-info "Invalid native managed-session options"
                      (cond-> {:kind (or (:kind (ex-data e)) :invalid-input)
                               :path (safe-native-path (:path (ex-data e)))
                               :reason (or (:reason (ex-data e)) :invalid-native-options)}
                        (:provider (ex-data e)) (assoc :provider (:provider (ex-data e)))))))))
(defn plan
  "No binary resolution/launch/config/auth/handshake. Common cwd is explicit
  process cwd and Codex thread cwd. No policy/model/persistence/experimental defaults.
  A planned transport is not native capability negotiation or an observed session.
  A :context reads its house rules and instruction files, as clajent.core/plan
  does: the plan reports it under :context and, when hermetic, the sealed argv
  and :launch (see clajent.internal.hermetic/session-launch)."
  [request]
  (validate-envelope! request)
  (when (and (= :claude (:provider request)) (contains? request :thread-timeout-ms))
    (invalid! [:thread-timeout-ms] :unsupported-provider-option))
  (let [{:keys [provider cwd]} request
        prepared (hermetic/prepare request (System/getenv))
        launch (when (:env prepared)
                 (hermetic/session-launch provider (get request :provider-options {}) prepared))
        options (or (:options launch) (get request :provider-options {}))
        native (cond-> (native-plan provider cwd options)
                 (contains? request :thread-timeout-ms)
                 (assoc :timeout-ms (:thread-timeout-ms request)))
        initialization (when (contains? request :initialization)
                         (initialization-plan provider (:initialization request)))]
    (cond-> {:status :planned :request request :provider provider
     :transport (case provider :claude :claude-duplex :codex :codex-app-server)
     :process {:binary (get request :binary (name provider)) :cwd cwd
               :argv (if (= provider :claude)
                       (:argv native)
                       (into ["app-server" "--listen" "stdio://"] (:argv launch)))}
     :native-options native}
      (contains? request :initialization) (assoc :initialization initialization)
      prepared (assoc :context (:report prepared))
      launch (assoc :launch (dissoc launch :argv)))))

(defn open-plan
  "Pure complete setup intent for a future opener. Does not admit filesystem/process
  state, encode extensions, create resources or establish readiness. Codex requires
  explicit initialization and a separate local thread-result wait; no hidden defaults."
  [request]
  (let [p (plan request)]
    (when (= :codex (:provider request))
      (doseq [key [:initialization :thread-timeout-ms]]
        (when-not (contains? request key) (invalid! [key] :missing-value))))
    p))
