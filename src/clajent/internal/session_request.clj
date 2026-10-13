(ns clajent.internal.session-request
  "Pure first managed-session envelope/plan slice; no open, initialize or ready claim."
  (:require [clajent.internal.claude-duplex :as claude]
            [clajent.internal.codex-thread :as codex-thread]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defn plain-map? [x] (and (map? x) (not (record? x))))
(defn cwd? [x]
  (and (string? x) (not (str/blank? x)) (not (str/includes? x "\u0000"))
       (.isAbsolute (io/file x))))
(def ^:private fields
  [[:provider true #(contains? #{:claude :codex} %) [:enum :claude :codex]]
   [:cwd true cwd? [:fn cwd?]]
   [:provider-options false plain-map? [:fn plain-map?]]])
(def envelope-schema
  "Optional Malli shape data derived from the same descriptors as envelope validation.
  Native option semantics are checked separately by their existing authorities."
  [:and [:fn plain-map?]
   (into [:map {:closed true}]
         (map (fn [[key required? _ schema]]
                [key {:optional (not required?)} schema]) fields))])

(defn- invalid! [path reason]
  (throw (ex-info "Invalid managed-session opening request"
                  {:kind :invalid-input :path path :reason reason})))
(defn validate-envelope!
  "Closed envelope shape; required provider/cwd, optional plain native options.
  Preserve original data/omission/false values. Lexical cwd only: no filesystem probe."
  [request]
  (when-not (plain-map? request) (invalid! [] :not-a-map))
  (when-not (every? (set (map first fields)) (keys request))
    (invalid! [] :unsupported-option))
  (doseq [[key required? valid?] fields]
    (cond
      (and required? (not (contains? request key))) (invalid! [key] :missing-value)
      (and (contains? request key) (not (valid? (get request key)))) (invalid! [key] :invalid-value)))
  request)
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
  "No binary resolution/launch/files/config/auth/handshake. Common cwd is explicit
  process cwd and Codex thread cwd. No policy/model/persistence/experimental defaults.
  A planned transport is not native capability negotiation or an observed session."
  [request]
  (validate-envelope! request)
  (let [{:keys [provider cwd]} request options (get request :provider-options {})
        native (native-plan provider cwd options)]
    {:status :planned :request request :provider provider
     :transport (case provider :claude :claude-duplex :codex :codex-app-server)
     :process {:binary (name provider) :cwd cwd
               :argv (if (= provider :claude) (:argv native) ["app-server" "--listen" "stdio://"])}
     :native-options native}))
