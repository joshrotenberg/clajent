(ns clajent.mcp.profiles
  "Profiles: named, partial assignments in an EDN file. A profile supplies
  defaults that explicit assignment fields override; the result is resolved
  once, before admission, and kept with the session."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def assignment-keys
  "Keys an assignment (and so a profile) may hold."
  #{:provider :prompt :cwd :model :effort :timeout-ms :ephemeral :native-options})

(def profile-keys (disj assignment-keys :prompt))

(defn- invalid [message data]
  (throw (ex-info message (assoc data :clajent.mcp/invalid true))))

(defn validate-profile [name profile]
  (when-not (map? profile)
    (invalid (str "profile " name " is not a map") {:profile name}))
  (when-let [unknown (seq (remove profile-keys (keys profile)))]
    (invalid (str "profile " name " has unknown keys: " (str/join ", " unknown))
             {:profile name :unknown (vec unknown)}))
  profile)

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

(defn resolve-assignment
  "Merge the named profile under the explicit fields. Explicit nil values are
  dropped first, so omitted and null mean the same thing; false is kept."
  [profiles profile-name explicit]
  (let [explicit (into {} (remove (comp nil? val)) explicit)
        base (if profile-name
               (or (get profiles (keyword profile-name))
                   (invalid (str "unknown profile " profile-name)
                            {:profile profile-name :known (sort (keys profiles))}))
               {})]
    (merge-with (fn [a b] (if (and (map? a) (map? b)) (merge a b) b))
                base explicit)))
