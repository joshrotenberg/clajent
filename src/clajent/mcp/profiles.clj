(ns clajent.mcp.profiles
  "Profiles: named, partial assignments in an EDN file. A profile supplies
  defaults that explicit assignment fields override; the result is resolved
  once, before admission, and kept with the session."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def assignment-keys
  "Keys an assignment (and so a profile) may hold."
  #{:provider :prompt :cwd :model :effort :timeout-ms :idle-timeout-ms :ephemeral :native-options :worktree :output-schema})

(def provider-names #{:claude :codex})

(def provider-specific
  "Fields that belong to one provider: in a profile with provider sections they
  may appear only inside a section."
  #{:model :effort :native-options})

(def section-keys
  "Keys a provider section may hold: the provider-specific fields and the
  shared ones it may override."
  #{:model :effort :native-options :timeout-ms :idle-timeout-ms :cwd :ephemeral})

(def profile-keys (into (disj assignment-keys :prompt) (conj provider-names :providers)))

(defn- invalid [message data]
  (throw (ex-info message (assoc data :clajent.mcp/invalid true))))

(defn- provider-key [p] (when (or (keyword? p) (string? p)) (provider-names (keyword p))))

(defn sectioned?
  "Whether profile has provider sections (:claude or :codex)."
  [profile]
  (boolean (some #(contains? profile %) provider-names)))

(defn candidates
  "The providers a profile may run on, in its order: :providers, else
  :provider, else nil."
  [profile]
  (cond (contains? profile :providers) (mapv keyword (:providers profile))
        (contains? profile :provider) [(keyword (:provider profile))]))

(defn validate-profile
  "profile, or an invalid ex-info naming what is wrong: unknown keys, both
  :provider and :providers, candidates that are not distinct supported
  providers, provider-specific fields at the top of a sectioned profile, or a
  candidate without a section."
  [name profile]
  (let [fail (fn [msg & [data]] (invalid (str "profile " (clojure.core/name name) " " msg) (merge {:profile name} data)))]
    (when-not (map? profile) (fail "is not a map"))
    (when-let [unknown (seq (remove profile-keys (keys profile)))]
      (fail (str "has unknown keys: " (str/join ", " unknown)) {:unknown (vec unknown)}))
    (when (and (contains? profile :provider) (contains? profile :providers))
      (fail "has both :provider and :providers; use one"))
    (when (contains? profile :providers)
      (let [ps (:providers profile)]
        (when-not (and (sequential? ps) (seq ps) (every? provider-key ps) (apply distinct? (map keyword ps)))
          (fail "has :providers that is not a list of distinct providers (claude, codex)"))))
    (doseq [p provider-names :when (contains? profile p)]
      (let [section (get profile p)]
        (when-not (map? section) (fail (str "has a " (clojure.core/name p) " section that is not a map")))
        (when-let [unknown (seq (remove section-keys (keys section)))]
          (fail (str "has unknown keys in its " (clojure.core/name p) " section: " (str/join ", " unknown))))))
    (when (or (sectioned? profile) (< 1 (count (candidates profile))))
      (when-let [loose (seq (filter #(contains? profile %) provider-specific))]
        (fail (str (if (sectioned? profile) "has provider sections" "lists several providers")
                   ", so its provider-specific fields (" (str/join ", " loose) ") belong inside "
                   (if (sectioned? profile) "them" "a section per provider"))
              {:loose (vec loose)})))
    (when (sectioned? profile)
      (when-let [missing (seq (remove #(contains? profile %) (candidates profile)))]
        (fail (str "names " (str/join ", " (map clojure.core/name missing)) " without a section for it"))))
    profile))

(defn parse
  "Profiles from EDN text: a map of keyword name to profile map."
  [text]
  (let [m (edn/read-string text)]
    (when-not (map? m) (invalid "profiles must be a map of name to profile" {}))
    (into {} (map (fn [[k v]] [(keyword k) (validate-profile k v)])) m)))

(defn default-path []
  (or (System/getenv "CLAJENT_MCP_PROFILES")
      (str (System/getProperty "user.home") "/.config/clajent-mcp/profiles.edn")))

(defn load-file*
  "Profiles from path, or {} when there is no file there."
  [path]
  (let [f (io/file path)]
    (if (.exists f) (parse (slurp f)) {})))

(defn lookup
  "The named profile, nil for no name, or an invalid ex-info."
  [profiles profile-name]
  (when profile-name
    (or (get profiles (keyword profile-name))
        (invalid (str "unknown profile " profile-name)
                 {:profile profile-name :known (sort (keys profiles))}))))

(defn- merge-fields [a b] (merge-with (fn [x y] (if (and (map? x) (map? y)) (merge x y) y)) a b))

(defn resolve-assignment
  "The named profile resolved for one provider, under the explicit fields.
  The provider is the explicit :provider, else chosen (picked by the engine
  among the profile's candidates), else the profile's own. A sectioned
  profile contributes its shared fields, then that provider's section; a
  provider without a section, or a flat profile with provider-specific fields
  asked to run on another provider, is an error. Explicit nil values are
  dropped first, so omitted and null mean the same thing; false is kept."
  ([profiles profile-name explicit] (resolve-assignment profiles profile-name explicit nil))
  ([profiles profile-name explicit chosen]
   (let [explicit (into {} (remove (comp nil? val)) explicit)
         base (or (lookup profiles profile-name) {})
         provider (some-> (or (:provider explicit) chosen (first (candidates base))) keyword)
         fields (if (sectioned? base)
                  (merge-fields (apply dissoc base :providers :provider provider-names)
                                (or (get base provider)
                                    (invalid (str "profile " (name profile-name) " has no "
                                                  (some-> provider name) " section")
                                             {:profile profile-name :provider provider})))
                  (let [own (some-> (first (candidates base)) keyword)]
                    (when (and own provider (not= own provider) (some #(contains? base %) provider-specific))
                      (invalid (str "profile " (name profile-name) " has settings only for " (name own))
                               {:profile profile-name :provider provider}))
                    (dissoc base :providers)))]
     (cond-> (merge-fields fields explicit)
       provider (assoc :provider provider)))))
