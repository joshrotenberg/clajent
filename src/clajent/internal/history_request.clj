(ns clajent.internal.history-request
  "Pure historical filename intent; no filesystem observation or live ownership."
  (:require [clajent.internal.codex-path :as path]
            [clajent.internal.session-data :as data]
            [clojure.string :as str])
  (:import (java.io File)))

(def max-files 1024)
(def max-path-length 4096)
(def max-id-length 1024)
(defn file-path? [x]
  (and (string? x) (<= (count x) max-path-length)
       (not (str/blank? x)) (path/absolute-root? x)))
(defn file-budget? [x] (and (integer? x) (<= 1 x max-files)))
(defn- paths? [x] (and (vector? x) (<= (count x) max-files) (every? file-path? x)))
(defn- budget-fits? [x]
  (and (data/plain-map? x) (vector? (:files x))
       (data/plain-map? (:limits x)) (file-budget? (get-in x [:limits :max-files]))
       (<= (count (:files x)) (get-in x [:limits :max-files]))))

(def schema
  [:and [:fn data/plain-map?]
   [:map {:closed true}
    [:provider [:enum :claude :codex]]
    [:mode [:enum :filename-and-stat]]
    [:files [:fn paths?]]
    [:limits [:and [:fn data/plain-map?]
              [:map {:closed true} [:max-files [:fn file-budget?]]]]]]
   [:fn budget-fits?]])

(defn- problem [request]
  (cond
    (not (data/plain-map? request)) {:path [] :reason :not-a-map}
    (not (every? #{:provider :mode :files :limits} (keys request)))
    {:path [] :reason :unsupported-option}
    (not (contains? request :provider)) {:path [:provider] :reason :missing-value}
    (not (#{:claude :codex} (:provider request))) {:path [:provider] :reason :invalid-value}
    (not (contains? request :mode)) {:path [:mode] :reason :missing-value}
    (not= :filename-and-stat (:mode request)) {:path [:mode] :reason :invalid-value}
    (not (contains? request :limits)) {:path [:limits] :reason :missing-value}
    (not (data/plain-map? (:limits request))) {:path [:limits] :reason :not-a-map}
    (not (every? #{:max-files} (keys (:limits request)))) {:path [:limits] :reason :unsupported-option}
    (not (contains? (:limits request) :max-files)) {:path [:limits :max-files] :reason :missing-value}
    (not (file-budget? (get-in request [:limits :max-files])))
    {:path [:limits :max-files] :reason :invalid-value}
    (not (contains? request :files)) {:path [:files] :reason :missing-value}
    (not (and (vector? (:files request)) (<= (count (:files request)) max-files)))
    {:path [:files] :reason :invalid-value}
    (not (budget-fits? request)) {:path [:files] :reason :budget-exceeded}
    :else (some (fn [[i value]] (when-not (file-path? value) {:path [:files i] :reason :invalid-value}))
                (map-indexed vector (:files request)))))

(defn check
  "Nil-pass request checker; bounded indexed diagnostic, no supplied values."
  [request]
  (when-let [p (problem request)] {:problems [p]}))
(defn validate!
  "Return original closed intent. Valid lexical input establishes no file access."
  [request]
  (when-let [p (problem request)]
    (throw (ex-info "Invalid historical filename intent" (assoc p :kind :invalid-input))))
  request)

(defn- filename [value]
  ;; File's lexical basename operation must not turn a trailing separator into a
  ;; candidate file identity. Parent resolution/stat/existence are not performed.
  (when-not (str/ends-with? value File/separator)
    (.getName (File. ^String value))))
(defn- claude-id [name]
  (when (and name (str/ends-with? name ".jsonl"))
    (let [stem (subs name 0 (- (count name) 6))]
      (when-not (str/blank? stem) stem))))
(defn- codex-id [name]
  ;; Explicit client recognition subset: rollout prefix, nonempty timestamp text,
  ;; canonical hexadecimal UUID tail. This is not a native continuation validator.
  (when name
    (second (re-matches #"rollout-.+-([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})\.jsonl" name))))
(defn- identity-intent [provider value]
  (if-let [id ((case provider :claude claude-id :codex codex-id) (filename value))]
    (if (> (count id) max-id-length)
      {:status :withheld :reason :identity-too-large :length (count id)}
      {:status :candidate :id id :basis :supplied-filename})
    {:status :unknown :reason :unrecognized-filename}))

(defn plan
  "Interpret supplied names only, preserving request/path order/duplicates.
  Candidate identities are derived from caller text, never observed file/header
  identity, existence, availability, provider origin, liveness or resume authority.
  No stat/content/home/config/worker/CLI/RPC/encoding or handle construction."
  [request]
  (validate! request)
  (let [provider (:provider request)]
    {:status :planned :request request :provider provider :mode (:mode request)
     :io :not-performed
     :entries (mapv (fn [value]
                      {:source {:kind (case provider :claude :claude-project-jsonl :codex :codex-rollout-jsonl)
                                :path value}
                       :identity (identity-intent provider value)
                       :availability :not-inspected}) (:files request))
     :coverage {:scope :supplied-files :files-requested (count (:files request))
                :files-inspected 0}}))
