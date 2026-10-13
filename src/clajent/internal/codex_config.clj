(ns clajent.internal.codex-config
  "Ordered raw config with bare dotted keys and explicit ownership checks."
  (:require [clojure.string :as str]))

(defn- parse-entry [index entry]
  (let [equals (str/index-of entry "=")
        key (when equals (str/trim (subs entry 0 equals)))]
    (when-not (and key (re-matches #"[A-Za-z0-9_-]+(?:\.[A-Za-z0-9_-]+)*" key))
      (throw (ex-info "Expected a bare dotted config key followed by '='"
                      {:kind :invalid-input :path [:provider-options :config-overrides index]})))
    {:index index :path (str/split (if (= key "use_legacy_landlock")
                                   "features.use_legacy_landlock" key) #"\.")}))

(defn- prefix? [a b]
  (and (<= (count a) (count b)) (= a (subvec b 0 (count a)))))

(defn- overlap? [a b] (or (prefix? a b) (prefix? b a)))

(defn- conflict! [entry other owner]
  (throw (ex-info "Config override overlaps another override or an owned setting"
                  (cond-> {:kind :unsupported-configuration :reason :conflicting-option
                           :path [:provider-options :config-overrides (:index entry)]
                           :config-key (str/join "." (:path entry))
                           :conflicting-key (str/join "." other)}
                    owner (assoc :owner owner)))))

(defn- owned-paths [options]
  (concat
   ;; These remain library/common-request controls even when omitted.
   (for [[key owner] [["model" [:model]] ["cwd" [:cwd]] ["prompt" [:prompt]]
                      ["session" [:session]] ["session_id" [:session]] ["thread_id" [:session]]
                      ["json" [:transport :json]] ["output_schema" [:output-schema]]
                      ["fork_from" [:provider-options :fork-from]]
                      ["output_last_message" [:transport :last-message]]]]
     [[key] owner])
   (for [[option key] [[:sandbox "sandbox_mode"] [:approval-policy "approval_policy"]
                      [:reasoning-effort "model_reasoning_effort"]
                      [:reasoning-summary "model_reasoning_summary"]
                      [:verbosity "model_verbosity"] [:web-search "web_search"]]
         :when (contains? options option)]
     [[key] [:provider-options option]])
   (when (:full-auto options) [[["sandbox_mode"] [:provider-options :full-auto]]])
   (when-let [owner (cond (contains? options :sandbox) :sandbox
                         (contains? options :approval-policy) :approval-policy
                         (:full-auto options) :full-auto
                         (:approve-for-me options) :approve-for-me)]
     [[["permissions"] [:provider-options owner]]])
   (when (:approve-for-me options)
     (for [key ["sandbox_mode" "approval_policy" "approvals_reviewer"]]
       [[key] [:provider-options :approve-for-me]]))
   (when (:dangerously-bypass-approvals-and-sandbox options)
     (for [key ["sandbox_mode" "approval_policy" "approvals_reviewer" "permissions"]]
       [[key] [:provider-options :dangerously-bypass-approvals-and-sandbox]]))
   (when (:dangerously-bypass-hook-trust options)
     [[["bypass_hook_trust"] [:provider-options :dangerously-bypass-hook-trust]]])
   (when (:oss options) [[["model_provider"] [:provider-options :oss]]])
   (when (contains? options :local-provider)
     [[["oss_provider"] [:provider-options :local-provider]]])
   (when (contains? options :rollout-budget)
     [[["features" "rollout_budget"] [:provider-options :rollout-budget]]])
   (when (:worktree options)
     [[["features" "worktrees"] [:provider-options :worktree]]])
   (for [option [:enabled-features :disabled-features] feature (get options option)]
     [["features" feature] [:provider-options option]])))

(defn validate
  "Entry string/vector/Unicode checks are performed by the options boundary."
  [options]
  (let [entries (mapv parse-entry (range) (get options :config-overrides []))
        owned (owned-paths options)]
    (doseq [entry entries]
      (doseq [earlier (take (:index entry) entries)
              :when (overlap? (:path entry) (:path earlier))]
        (conflict! entry (:path earlier) nil))
      (doseq [[path owner] owned :when (overlap? (:path entry) path)]
        (conflict! entry path owner)))
    options))

(defn argv [entries]
  (into [] (mapcat #(if (str/starts-with? % "-") [(str "--config=" %)] ["-c" %])) entries))
