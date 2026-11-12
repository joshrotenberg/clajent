(ns clajent.codex-options-test
  "Native Codex option behavior using pure plans; no provider is invoked."
  (:require [clajent.codex]
            [clajent.core :as core]
            [clajent.internal.request :as request]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def cwd (.getCanonicalPath (java.io.File. ".")))
(def prompt "--literal-prompt\nReview λ; $(not-a-shell-command).")
(def session-id "c5bcce9c-3562-4d6f-b665-447d9b410333")
(def base {:provider :codex :cwd cwd :prompt prompt})
(defn plan
  ([options] (plan options false))
  ([options resumed?]
   (core/plan (cond-> (assoc base :provider-options options)
                resumed? (assoc :session {:provider :codex :id session-id})))))
(defn values-of [args flag]
  (let [prefix (str flag "=")]
    (into [] (keep-indexed (fn [i value]
                            (cond
                              (= value flag) (get args (inc i))
                              (str/starts-with? value prefix) (subs value (count prefix))))) args)))
(defn present? [args flag] (boolean (some #{flag} args)))
(defn error-kind [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:kind (ex-data e)))))

(def boolean-flags
  {:strict-config "--strict-config"
   :skip-git-repo-check "--skip-git-repo-check"
   :ephemeral "--ephemeral"
   :ignore-user-config "--ignore-user-config"
   :ignore-rules "--ignore-rules"
   :worktree "--worktree"
   :dangerously-bypass-approvals-and-sandbox "--dangerously-bypass-approvals-and-sandbox"
   :dangerously-bypass-hook-trust "--dangerously-bypass-hook-trust"})

(deftest shared-options-preserve-fresh-and-resumed-invocations
  (doseq [resumed? [false true]]
    (testing (str "resumed=" resumed?)
      (let [options (cond-> {:images ["relative image.png" "/not-read-by-planning/λ.png"]
                     :enabled-features ["feature_one" "future-feature-2"]
                     :disabled-features ["feature_off"]
                     :strict-config true :skip-git-repo-check true :ephemeral true
                     :ignore-user-config true :ignore-rules true
                     :dangerously-bypass-hook-trust true
                     :cyber-access-program "daybreak_blue"
                     :sandbox "read-only" :approval-policy "never"}
                      (not resumed?) (assoc :thread-source "custom-source"))
            schema {"type" "object" "properties" {"answer" {"type" "string"}}}
            req (cond-> (assoc base :model "chosen-model" :provider-options options
                               :output-schema schema :metadata {:caller :test})
                  resumed? (assoc :session {:provider :codex :id session-id}))
            p (core/plan req {:binary "/not-launched/codex with spaces"})
            args (:argv p)]
        (is (= (if resumed? ["exec" "resume"] ["exec"])
               (subvec args 0 (if resumed? 2 1))))
        (is (= (if resumed? [session-id "-"] ["-"])
               (vec (take-last (if resumed? 2 1) args))))
        (is (= (:images options) (values-of args "--image")))
        (is (= (:enabled-features options) (values-of args "--enable")))
        (is (= (:disabled-features options) (values-of args "--disable")))
        (is (= (if resumed? [] ["custom-source"]) (values-of args "--thread-source")))
        (is (= ["daybreak_blue"] (values-of args "--cyber-access-program")))
        (is (= ["chosen-model"] (values-of args "--model")))
        (is (= #{"sandbox_mode=\"read-only\"" "approval_policy=\"never\""}
               (set (values-of args "-c"))))
        (doseq [[key flag] boolean-flags :when (true? (get options key))]
          (is (present? args flag) (str key)))
        (is (= 1 (count (filter #{"--json"} args))))
        (is (= ["{clajent:last-message}"] (values-of args "--output-last-message")))
        (is (= ["{clajent:output-schema}"] (values-of args "--output-schema")))
        (is (= [{:id :last-message :placeholder "{clajent:last-message}"}
                {:id :output-schema :placeholder "{clajent:output-schema}"
                 :content (json/write-str schema)}]
               (:artifacts p)))
        (is (= prompt (:stdin p)))
        (is (= cwd (:cwd p)))
        (is (= "/not-launched/codex with spaces" (:executable p)))
        (is (not-any? #{prompt} args))
        (is (= p (edn/read-string (pr-str p))))))))

(deftest native-translation-preserves-all-shared-options
  (doseq [resumed? [false true]]
    (let [options (cond-> {:images ["image.png"] :enabled-features ["future_flag"]
                   :disabled-features ["other_flag"] :strict-config true
                   :skip-git-repo-check false :ephemeral false :ignore-user-config true
                   :ignore-rules false :worktree false
                   :dangerously-bypass-approvals-and-sandbox false
                   :dangerously-bypass-hook-trust false
                   :cyber-access-program "standard" :json true :prompt-via-stdin true}
                    (not resumed?) (assoc :thread-source "native"))
          native (cond-> (merge {:prompt prompt :cwd cwd :timeout-ms 500
                                :metadata {:caller :native}} options)
                   resumed? (assoc :resume session-id))
          req (request/native-request :codex native)]
      (is (= options (:provider-options req)))
      (is (= (when resumed? {:provider :codex :id session-id}) (:session req)))
      (is (= 500 (:timeout-ms req)))
      (is (= {:caller :native} (:metadata req)))
      (is (= (plan options resumed?) (core/plan req))))))

(deftest ordinary-booleans-emit-only-when-enabled
  (doseq [resumed? [false true]
          [key flag] boolean-flags]
    (when-not (and resumed? (= key :worktree))
      (is (present? (:argv (plan {key true} resumed?)) flag) (str key " true")))
    (is (= (plan {} resumed?) (plan {key false} resumed?)) (str key " false")))
  (doseq [resumed? [false true]]
    (is (= (plan {} resumed?)
           (plan {:images [] :enabled-features [] :disabled-features []} resumed?)))))

(deftest scalar-leading-dashes-remain-data
  (doseq [resumed? [false true]]
    (let [p (plan (cond-> {:images ["--help.png" "--image=literal.png"]}
                    (not resumed?) (assoc :thread-source "--help")) resumed?)
          args (:argv p)]
      (is (present? args "--image=--help.png"))
      (is (present? args "--image=--image=literal.png"))
      (when-not resumed? (is (present? args "--thread-source=--help")))
      (is (not-any? #{"--help" "--help.png" "--image=literal.png"} args))
      (is (= prompt (:stdin p))))))

(deftest image-values-stop-before-session-and-stdin-positionals
  (doseq [resumed? [false true]
          paths [["image.png"] ["first image.png" "second.png"] ["--literal.png"]]]
    (let [args (:argv (plan {:images paths} resumed?))]
      (is (= paths (values-of args "--image")))
      (is (= (if resumed? ["--" session-id "-"] ["--" "-"])
             (vec (take-last (if resumed? 3 2) args)))))))

(deftest fixed-transport-assertions-do-not-duplicate-runner-flags
  (doseq [resumed? [false true]]
    (is (= (plan {} resumed?) (plan {:json true :prompt-via-stdin true} resumed?))))
  (doseq [key [:json :prompt-via-stdin]]
    (is (= :unsupported-configuration (error-kind #(plan {key false}))))
    (doseq [bad [nil 1 "true" :true]]
      (is (= :invalid-input (error-kind #(plan {key bad}))) (pr-str [key bad])))))

(deftest native-options-reject-invalid-shapes
  (doseq [key (keys boolean-flags)
          bad [nil 0 "true" :true []]]
    (is (= :invalid-input (error-kind #(plan {key bad}))) (pr-str [key bad])))
  (doseq [bad [nil "image.png" '("image.png") [nil] [0] [""] ["  "] ["bad\u0000path"]
               ["one,two.png"]]]
    (is (= :invalid-input (error-kind #(plan {:images bad}))) (pr-str bad)))
  (doseq [key [:enabled-features :disabled-features]
          bad [nil "feature" '("feature") [nil] [0] [""] ["two words"]
               ["--help"] ["a.b"] ["1feature"] ["future\u0000flag"]]]
    (is (= :invalid-input (error-kind #(plan {key bad}))) (pr-str [key bad])))
  (doseq [bad [nil 3 :source "" "  " "bad\u0000source"]]
    (is (= :invalid-input (error-kind #(plan {:thread-source bad}))) (pr-str bad)))
  (doseq [bad [nil 3 :standard]]
    (is (= :invalid-input (error-kind #(plan {:cyber-access-program bad}))) (pr-str bad)))
  (doseq [bad ["future" "Standard" "daybreak-blue"]]
    (is (= :unsupported-configuration
           (error-kind #(plan {:cyber-access-program bad}))) (pr-str bad)))
  (doseq [value ["standard" "daybreak_blue" "daybreak_red"]]
    (is (= [value] (values-of (:argv (plan {:cyber-access-program value}))
                             "--cyber-access-program")))))

(deftest conflicting-options-are-rejected
  (doseq [options [{:enabled-features ["shared"] :disabled-features ["shared"]}
                   {:dangerously-bypass-approvals-and-sandbox true :sandbox "read-only"}
                   {:dangerously-bypass-approvals-and-sandbox true :sandbox "workspace-write"}
                   {:dangerously-bypass-approvals-and-sandbox true :approval-policy "on-request"}]
          resumed? [false true]]
    (is (= :unsupported-configuration (error-kind #(plan options resumed?))) (pr-str options)))
  (let [args (:argv (plan {:dangerously-bypass-approvals-and-sandbox true
                           :sandbox "danger-full-access" :approval-policy "never"}))]
    (is (present? args "--dangerously-bypass-approvals-and-sandbox"))
    (is (= #{"sandbox_mode=\"danger-full-access\"" "approval_policy=\"never\""}
           (set (values-of args "-c"))))))

(deftest native-worktree-and-source-restrictions-are-not-silently-ignored
  (doseq [options [{:worktree true :ephemeral true}
                   {:worktree true :ignore-user-config true}
                   {:worktree true :disabled-features ["worktrees"]}]]
    (is (= :unsupported-configuration (error-kind #(plan options))) (pr-str options)))
  (doseq [options [{:worktree true} {:thread-source "user"} {:thread-source "custom-source"}]]
    (is (= :unsupported-configuration (error-kind #(plan options true))) (pr-str options)))
  (doseq [resumed? [false true]]
    (is (= (plan {:ephemeral true :ignore-user-config true
                 :disabled-features ["worktrees"]} resumed?)
           (plan {:worktree false :ephemeral true :ignore-user-config true
                  :disabled-features ["worktrees"]} resumed?))))
  (let [args (:argv (plan {:worktree true :enabled-features ["worktrees"]
                           :thread-source "isolated-review"}))]
    (is (present? args "--worktree"))
    (is (= ["worktrees"] (values-of args "--enable")))
    (is (= ["isolated-review"] (values-of args "--thread-source")))))

(deftest unsupported-surface-and-duplicate-common-options-are-explicit
  (doseq [options [{:typo true} {:enable ["one"]} {:disable ["one"]}
                   {:config ["key=value"]} {:effort "high"} {:last true}
                   {:fork "session"}
                   {:output-last-message "owned-by-runner.txt"} {:prompt "duplicate"}
                   {:model "duplicate"} {:resume "duplicate"} {:output-schema true}]]
    (is (= :unsupported-configuration (error-kind #(plan options))) (pr-str options)))
  (doseq [options [{:enable ["one"]} {:last true} {:session {:id "duplicate"}}]]
    (is (= :unsupported-configuration
           (error-kind #(request/native-request :codex (merge {:prompt prompt :cwd cwd} options)))))))

(deftest validation-remains-data-only-and-checks-native-options
  (let [req (assoc base :cwd "/missing-clajent-codex-plan-dir"
                       :provider-options {:images ["missing-image.png"] :worktree true
                                          :enabled-features ["unregistered_future_feature"]})]
    (is (= req (request/validate-data req)))
    (is (= :invalid-input (error-kind #(request/validate-data
                                      (assoc req :provider-options {:images [nil]})))))))

(def reasoning-and-search-enums
  {:reasoning-summary ["model_reasoning_summary" ["auto" "concise" "detailed" "none"]]
   :verbosity ["model_verbosity" ["low" "medium" "high"]]
   :web-search ["web_search" ["disabled" "cached" "indexed" "live"]]})

(deftest reasoning-and-search-map-to-ordered-native-config
  (doseq [resumed? [false true]]
    (let [options {:web-search "indexed" :verbosity "high"
                   :reasoning-summary "detailed" :reasoning-effort "custom-effort"
                   :approval-policy "never" :sandbox "read-only"}
          args (:argv (plan options resumed?))]
      (is (= ["sandbox_mode=\"read-only\"" "approval_policy=\"never\""
              "model_reasoning_effort=\"custom-effort\""
              "model_reasoning_summary=\"detailed\"" "model_verbosity=\"high\""
              "web_search=\"indexed\""]
             (values-of args "-c")))
      (is (= (if resumed? [session-id "-"] ["-"])
             (vec (take-last (if resumed? 2 1) args))))
      (is (not-any? #{"--effort" "--reasoning-effort" "--reasoning-summary"
                     "--verbosity" "--search" "--web-search"} args))))
  (doseq [resumed? [false true]]
    (is (= [] (values-of (:argv (plan {} resumed?)) "-c"))))
  (doseq [resumed? [false true]
          [key [config-key values]] reasoning-and-search-enums
          value values]
    (is (= [(str config-key "=\"" value "\"")]
           (values-of (:argv (plan {key value} resumed?)) "-c"))
        (pr-str [key value resumed?]))))

(deftest native-reasoning-and-search-translation-preserves-values
  (doseq [resumed? [false true]]
    (let [options {:reasoning-effort " custom/effort " :reasoning-summary "none"
                   :verbosity "low" :web-search "disabled"}
          native (cond-> (merge {:prompt prompt :cwd cwd} options)
                   resumed? (assoc :resume session-id))
          req (request/native-request :codex native)]
      (is (= options (:provider-options req)))
      (is (= (plan options resumed?) (core/plan req)))
      (is (= req (request/validate-data req)))))
  (let [req (assoc base :cwd "/missing-clajent-reasoning-plan-dir"
                       :provider-options {:reasoning-effort "future-model-effort"
                                          :reasoning-summary "auto" :verbosity "medium"
                                          :web-search "cached"})]
    (is (= req (request/validate-data req)))))

(deftest reasoning-effort-keeps-native-custom-values
  (doseq [resumed? [false true]
          value ["none" "minimal" "low" "medium" "high" "xhigh" "max" "ultra"
                 "future-model-effort" " custom value " "--help" "custom/λ🦀"]]
    (let [p (plan {:reasoning-effort value} resumed?)]
      (is (= [(str "model_reasoning_effort=\"" value "\"")]
             (values-of (:argv p) "-c")))
      (is (= prompt (:stdin p))))))

(deftest reasoning-effort-is-one-valid-toml-string
  (let [value "custom/λ🦀 \"quoted\"\\tail\n\r\t\b\f\u0001\u007f"
        literal "\"custom/λ🦀 \\\"quoted\\\"\\\\tail\\n\\r\\t\\b\\f\\u0001\\u007f\""]
    (doseq [resumed? [false true]]
      (let [p (plan {:reasoning-effort value} resumed?)
            overrides (values-of (:argv p) "-c")]
        (is (= [(str "model_reasoning_effort=" literal)] overrides))
        ;; This literal uses the shared JSON/TOML basic-string escape subset.
        ;; Decoding also proves that supplementary Unicode and controls survive.
        (is (= value (json/read-str (subs (first overrides) (count "model_reasoning_effort=")))))
        (is (= p (edn/read-string (pr-str p)))))))
  (doseq [value [(str (char 0xd800)) (str (char 0xdc00))
                 (str "a" (char 0xd800) "b")
                 (str (char 0xdc00) (char 0xd800))]]
    (is (= :invalid-input (error-kind #(plan {:reasoning-effort value}))))))

(deftest reasoning-and-search-validation-is-strict-about-types
  (doseq [key [:reasoning-effort :reasoning-summary :verbosity :web-search]
          value [nil false 3 :high [] {}]]
    (is (= :invalid-input (error-kind #(plan {key value}))) (pr-str [key value]))
    (is (= :invalid-input
           (error-kind #(request/native-request :codex
                                                {:prompt prompt :cwd cwd key value})))
        (pr-str [key value])))
  (doseq [value ["" " \t\n " "custom\u0000effort"]]
    (is (= :invalid-input (error-kind #(plan {:reasoning-effort value}))) (pr-str value)))
  (doseq [[key [_ values]] reasoning-and-search-enums
          value ["" "unknown" (str/upper-case (first values)) (str " " (first values))
                 (str (first values) " ") (str (first values) "\u0000")]]
    (is (= :unsupported-configuration (error-kind #(plan {key value}))) (pr-str [key value])))
  (doseq [[key value] [[:reasoning-effort "high"] [:reasoning-summary "auto"]
                       [:verbosity "low"] [:web-search "live"]]]
    (is (= :invalid-input (error-kind #(core/plan (assoc base key value)))) (str key)))
  (doseq [options [{:effort "high"} {:search true} {:search "live"} {:search-mode "cached"}
                   {:model-reasoning-effort "high"} {:model-verbosity "low"}]]
    (is (= :unsupported-configuration (error-kind #(plan options))) (pr-str options))))

(deftest explicit-search-and-legacy-features-are-preserved-together
  (doseq [resumed? [false true]
          [mode feature-key flag] [["disabled" :enabled-features "--enable"]
                                   ["live" :disabled-features "--disable"]]]
    (let [features ["web_search_request" "web_search_cached"]
          args (:argv (plan {:web-search mode feature-key features} resumed?))]
      (is (= [(str "web_search=\"" mode "\"")] (values-of args "-c")))
      (is (= features (values-of args flag))))))

(deftest parent-options-precede-resume-and-keep-shared-options-after-it
  (doseq [resumed? [false true]]
    (let [options {:color "never" :add-dirs ["relative directory" "/missing/with,comma"]
                   :local-provider "ollama" :oss true :profile "review_42"
                   :sandbox "read-only" :reasoning-effort "custom-effort"
                   :images ["missing-image.png"] :skip-git-repo-check true}
          p (plan options resumed?)
          args (:argv p)
          prefix (cond-> ["exec" "--profile" "review_42" "--oss"
                          "--local-provider" "ollama" "--add-dir" "relative directory"
                          "--add-dir" "/missing/with,comma" "--color" "never"]
                   resumed? (conj "resume"))
          suffix (subvec args (count prefix))]
      (is (= prefix (subvec args 0 (count prefix))))
      (is (= ["--json" "--output-last-message" "{clajent:last-message}"]
             (subvec suffix 0 3)))
      (is (not-any? #{"--profile" "--oss" "--local-provider" "--add-dir" "--color"} suffix))
      (is (= ["sandbox_mode=\"read-only\"" "model_reasoning_effort=\"custom-effort\""]
             (values-of suffix "-c")))
      (is (= ["missing-image.png"] (values-of suffix "--image")))
      (is (present? suffix "--skip-git-repo-check"))
      (is (= (if resumed? ["--" session-id "-"] ["--" "-"])
             (vec (take-last (if resumed? 3 2) args))))
      (is (= prompt (:stdin p)))
      (is (= cwd (:cwd p)))
      (is (= p (edn/read-string (pr-str p)))))))

(deftest parent-options-native-and-common-translation-agree
  (doseq [resumed? [false true]]
    (let [options {:profile "Exact_Profile" :oss true :local-provider "lmstudio"
                   :add-dirs ["/does-not-exist/clajent-a" "/does-not-exist/clajent-b"]
                   :color "always"}
          native (cond-> (merge {:prompt prompt :cwd cwd} options)
                   resumed? (assoc :resume session-id))
          req (request/native-request :codex native)]
      (is (= options (:provider-options req)))
      (is (= (plan options resumed?) (core/plan req)))
      (is (= req (request/validate-data req)))))
  (let [native {:prompt prompt :cwd "/missing-clajent-parent-options-dir"
                :profile "not-read-during-validation" :oss true :local-provider "ollama"
                :add-dirs ["missing-dir"] :color "auto"}
        req (request/native-request :codex native)]
    (is (= req (request/validate-data req)))))

(deftest parent-option-defaults-enums-and-native-value-spelling
  (doseq [resumed? [false true]]
    (is (= (plan {} resumed?) (plan {:oss false :add-dirs []} resumed?)))
    (let [args (:argv (plan {:oss true} resumed?))]
      (is (= ["exec" "--oss"] (subvec args 0 2)))
      (is (= [] (values-of args "--local-provider")))))
  (doseq [resumed? [false true]
          profile ["default" "review-profile" "profile_2" "MiXeD" "42" "-literal" "--"]]
    (is (= [profile] (values-of (:argv (plan {:profile profile} resumed?)) "--profile"))))
  (doseq [resumed? [false true]
          provider ["lmstudio" "ollama" "custom-provider" "-literal-provider"
                    " provider with spaces " "λ🦀"]]
    (is (= [provider] (values-of (:argv (plan {:oss true :local-provider provider} resumed?))
                                "--local-provider"))))
  (doseq [resumed? [false true]
          color ["always" "never" "auto"]]
    (is (= [color] (values-of (:argv (plan {:color color} resumed?)) "--color")))))

(deftest parent-values-remain-whole-arguments
  (doseq [resumed? [false true]]
    (let [dirs ["--literal-dir" "space and λ" "one,two" "repeat" "repeat"]
          args (:argv (plan {:profile "--literal-profile" :add-dirs dirs
                             :oss true :local-provider "--literal-provider"} resumed?))
          prefix ["exec" "--profile=--literal-profile" "--oss"
                  "--local-provider=--literal-provider" "--add-dir=--literal-dir"
                  "--add-dir" "space and λ" "--add-dir" "one,two"
                  "--add-dir" "repeat" "--add-dir" "repeat"]]
      (is (= prefix (subvec args 0 (count prefix))))
      (is (= dirs (values-of args "--add-dir")))
      (is (= ["--literal-profile"] (values-of args "--profile")))
      (is (= ["--literal-provider"] (values-of args "--local-provider")))
      (is (not-any? #{"--literal-profile" "--literal-provider" "--literal-dir"} args))
      (when resumed?
        (is (= "resume" (get args (count prefix))))))))

(deftest parent-option-shapes-and-enums-are-validated
  (doseq [profile [nil 1 :default "" " " "name.toml" "a/b" "a\\b" "two words"
                   "profile\n" "λ" "bad\u0000name"]]
    (is (= :invalid-input (error-kind #(plan {:profile profile}))) (pr-str profile)))
  (doseq [oss [nil 0 "true" :true []]]
    (is (= :invalid-input (error-kind #(plan {:oss oss}))) (pr-str oss)))
  (doseq [dirs [nil "one" '("one") #{"one"} [nil] [1] [""] ["  "] ["bad\u0000dir"]]]
    (is (= :invalid-input (error-kind #(plan {:add-dirs dirs}))) (pr-str dirs)))
  (doseq [key [:local-provider :color]
          value [nil false 1 :auto []]]
    (is (= :invalid-input (error-kind #(plan {:oss true key value}))) (pr-str [key value])))
  (doseq [value ["" " \t\n " "lmstudio\u0000"]]
    (is (= :invalid-input
           (error-kind #(plan {:oss true :local-provider value}))) (pr-str value)))
  (doseq [value ["" "future" "Always" "never " "auto\u0000"]]
    (is (= :unsupported-configuration (error-kind #(plan {:color value}))) (pr-str value)))
  (doseq [[key value] [[:profile "default"] [:oss true] [:local-provider "ollama"]
                       [:add-dirs ["path"]] [:color "auto"]]]
    (is (= :invalid-input (error-kind #(core/plan (assoc base key value)))) (str key))))

(deftest local-provider-needs-explicit-oss-mode
  (doseq [resumed? [false true]
          options [{:local-provider "ollama"} {:oss false :local-provider "lmstudio"}]]
    (let [error (try (plan options resumed?) nil
                    (catch clojure.lang.ExceptionInfo e (ex-data e)))]
      (is (= {:kind :unsupported-configuration :reason :conflicting-option
              :keys [:local-provider :oss]}
             (select-keys error [:kind :reason :keys])))))
  (is (= :unsupported-configuration
         (error-kind #(request/native-request :codex
                                              {:prompt prompt :cwd cwd :local-provider "ollama"})))))

(deftest selected-profile-cannot-be-ignored
  (doseq [resumed? [false true]]
    (let [error (try (plan {:profile "selected" :ignore-user-config true} resumed?) nil
                    (catch clojure.lang.ExceptionInfo e (ex-data e)))]
      (is (= {:kind :unsupported-configuration :reason :conflicting-option
              :keys [:profile :ignore-user-config]}
             (select-keys error [:kind :reason :keys]))))
    (is (= (plan {:profile "selected"} resumed?)
           (plan {:profile "selected" :ignore-user-config false} resumed?)))))

(deftest automatic-approval-review-uses-the-exec-parent-on-both-paths
  (doseq [resumed? [false true]]
    (let [options {:approve-for-me true :sandbox "workspace-write"
                   :approval-policy "on-request" :images ["fixture.png"]}
          p (plan options resumed?)
          args (:argv p)
          native (cond-> (merge {:prompt prompt :cwd cwd} options)
                   resumed? (assoc :resume session-id))]
      (is (= (if resumed? ["exec" "--approve-for-me" "resume"] ["exec" "--approve-for-me"])
             (subvec args 0 (if resumed? 3 2))))
      (is (= 1 (count (filter #{"--approve-for-me"} args))))
      (is (= ["sandbox_mode=\"workspace-write\"" "approval_policy=\"on-request\""]
             (values-of args "-c")))
      (is (= (if resumed? ["--" session-id "-"] ["--" "-"])
             (vec (take-last (if resumed? 3 2) args))))
      (is (= p (core/plan (request/native-request :codex native)))))
    (is (= [] (values-of (:argv (plan {:approve-for-me true} resumed?)) "-c")))
    (is (= (plan {} resumed?) (plan {:approve-for-me false} resumed?)))))

(deftest full-auto-is-a-sandbox-only-compatibility-option
  (doseq [resumed? [false true]]
    (is (= (plan {:sandbox "workspace-write"} resumed?)
           (plan {:full-auto true} resumed?)))
    (is (= (plan {:sandbox "workspace-write" :approval-policy "never"} resumed?)
           (plan {:full-auto true :sandbox "workspace-write" :approval-policy "never"} resumed?)))
    (is (= (plan {:approve-for-me true :sandbox "workspace-write"} resumed?)
           (plan {:approve-for-me true :full-auto true} resumed?)))
    (is (= (plan {} resumed?) (plan {:full-auto false} resumed?)))
    (let [args (:argv (plan {:full-auto true} resumed?))]
      (is (= ["sandbox_mode=\"workspace-write\""] (values-of args "-c")))
      (is (not-any? #{"--full-auto" "--approve-for-me" "--sandbox"} args)))
    (let [req (request/native-request :codex
                                      (cond-> {:prompt prompt :cwd cwd :full-auto true}
                                        resumed? (assoc :resume session-id)))]
      (is (= {:full-auto true} (:provider-options req)))
      (is (= (plan {:full-auto true} resumed?) (core/plan req))))))

(deftest approval-mode-types-and-conflicts-fail-explicitly
  (doseq [key [:full-auto :approve-for-me] value [nil 1 "true" :true []]]
    (is (= :invalid-input (error-kind #(plan {key value}))) (pr-str [key value])))
  (doseq [resumed? [false true]
          [options keys]
          [[{:full-auto true :sandbox "read-only"} [:full-auto :sandbox]]
           [{:full-auto true :sandbox "danger-full-access"} [:full-auto :sandbox]]
           [{:full-auto true :dangerously-bypass-approvals-and-sandbox true}
            [:full-auto :dangerously-bypass-approvals-and-sandbox]]
           [{:approve-for-me true :sandbox "read-only"} [:approve-for-me :sandbox]]
           [{:approve-for-me true :sandbox "danger-full-access"} [:approve-for-me :sandbox]]
           [{:approve-for-me true :approval-policy "never"} [:approve-for-me :approval-policy]]
           [{:approve-for-me true :dangerously-bypass-approvals-and-sandbox true}
            [:approve-for-me :dangerously-bypass-approvals-and-sandbox]]]]
    (let [error (try (plan options resumed?) nil
                    (catch clojure.lang.ExceptionInfo e (ex-data e)))]
      (is (= {:kind :unsupported-configuration :reason :conflicting-option :keys keys}
             (select-keys error [:kind :reason :keys])) (pr-str options)))))

(deftest rollout-budget-defaults-and-explicit-values-survive-both-paths
  (doseq [resumed? [false true]
          [budget expected]
          [[{:limit-tokens 100}
            "features.rollout_budget={enabled=true,limit_tokens=100,reminder_at_remaining_tokens=[],sampling_token_weight=1.0,prefill_token_weight=1.0}"]
           [{:limit-tokens 100 :reminder-at-remaining-tokens [90 10 90]
             :sampling-token-weight 1.5 :prefill-token-weight 0}
            "features.rollout_budget={enabled=true,limit_tokens=100,reminder_at_remaining_tokens=[90,10,90],sampling_token_weight=1.5,prefill_token_weight=0.0}"]
           [{:limit-tokens Long/MAX_VALUE :sampling-token-weight 1/2 :prefill-token-weight 0.25M}
            "features.rollout_budget={enabled=true,limit_tokens=9223372036854775807,reminder_at_remaining_tokens=[],sampling_token_weight=0.5,prefill_token_weight=0.25}"]]]
    (let [options {:rollout-budget budget}
          native (cond-> (merge {:prompt prompt :cwd cwd} options)
                   resumed? (assoc :resume session-id))
          req (request/native-request :codex native)
          p (plan options resumed?)]
      (is (= [expected] (values-of (:argv p) "-c")))
      (is (= options (:provider-options req)))
      (is (= p (core/plan req)))
      (is (= p (edn/read-string (pr-str p))))
      (is (= (if resumed? [session-id "-"] ["-"])
             (vec (take-last (if resumed? 2 1) (:argv p))))))))

(deftest rollout-budget-order-and-data-only-validation
  (let [options {:full-auto true :reasoning-effort "high" :rollout-budget {:limit-tokens 1}
                 :enabled-features ["other_feature"]}
        args (:argv (plan options))
        config (values-of args "-c")
        req (assoc base :cwd "/not-present/clajent-budget" :provider-options options)]
    (is (= ["sandbox_mode=\"workspace-write\"" "model_reasoning_effort=\"high\""]
           (subvec config 0 2)))
    (is (= 3 (count config)))
    (is (str/starts-with? (last config) "features.rollout_budget={"))
    (is (= ["other_feature"] (values-of args "--enable")))
    (is (= req (request/validate-data req))))
  (is (= [] (values-of (:argv (plan {})) "-c")))
  (is (= :invalid-input (error-kind #(core/plan (assoc base :rollout-budget {:limit-tokens 100}))))))

(defrecord BudgetRecord [limit-tokens])

(deftest rollout-budget-rejects-malformed-maps-and-limits
  (doseq [budget [nil false 100 [] '(100) (->BudgetRecord 100)]]
    (is (= :invalid-input (error-kind #(plan {:rollout-budget budget}))) (pr-str budget)))
  (doseq [limit [nil false 0 -1 1.0 1M "100" (inc (bigint Long/MAX_VALUE))]]
    (let [error (try (plan {:rollout-budget {:limit-tokens limit}}) nil
                    (catch clojure.lang.ExceptionInfo e (ex-data e)))]
      (is (= :invalid-input (:kind error)))
      (is (= [:provider-options :rollout-budget :limit-tokens] (:path error)))))
  (is (= :invalid-input (error-kind #(plan {:rollout-budget {}}))))
  (doseq [budget [{:limit-tokens 100 :enabled true} {:limit-tokens 100 :typo 1}
                  {"limit_tokens" 100}]]
    (is (= :unsupported-configuration (error-kind #(plan {:rollout-budget budget}))))))

(deftest rollout-budget-validates-reminders-and-native-float-weights
  (doseq [reminders [nil '(10) #{10} "10" [nil] [0] [-1] [100] [101] [1.0] ["10"]]]
    (is (= :invalid-input
           (error-kind #(plan {:rollout-budget {:limit-tokens 100
                                                :reminder-at-remaining-tokens reminders}})))
        (pr-str reminders)))
  (doseq [key [:sampling-token-weight :prefill-token-weight]
          weight [nil false "1" :one -1 -1e-999M Double/NaN
                  Double/POSITIVE_INFINITY Double/NEGATIVE_INFINITY 1e999M]]
    (is (= :invalid-input (error-kind #(plan {:rollout-budget {:limit-tokens 100 key weight}})))
        (pr-str [key weight])))
  (doseq [weight [0 -0.0 1/2 0.25M Double/MIN_VALUE Double/MAX_VALUE]]
    (is (map? (plan {:rollout-budget {:limit-tokens 100 :sampling-token-weight weight}})))))

(deftest rollout-budget-feature-toggles-cannot-replace-the-typed-table
  (doseq [resumed? [false true] key [:enabled-features :disabled-features]]
    (let [error (try (plan {:rollout-budget {:limit-tokens 100} key ["rollout_budget"]} resumed?) nil
                    (catch clojure.lang.ExceptionInfo e (ex-data e)))]
      (is (= {:kind :unsupported-configuration :reason :conflicting-option
              :keys [:rollout-budget key]}
             (select-keys error [:kind :reason :keys])))))
  (is (= :unsupported-configuration
         (error-kind #(request/native-request :codex
                                              {:prompt prompt :cwd cwd :rollout-budget {:limit-tokens 100}
                                               :disabled-features ["rollout_budget"]})))))

(deftest raw-config-keeps-entry-order-and-native-value-syntax
  (doseq [resumed? [false true]]
    (let [entries ["model_context_window=4096" "shell_environment_policy.inherit=none"
                   "future.inline={a=1,b=\"x=y\"}" "future.array=[1, 2]"
                   " future.empty = " "future.text=unquoted value λ\nnext line"
                   "-future=true"]
          options {:config-overrides entries :reasoning-effort "high"}
          args (:argv (plan options resumed?))
          native (cond-> (merge {:prompt prompt :cwd cwd} options)
                   resumed? (assoc :resume session-id))
          req (request/native-request :codex native)]
      (is (= (into ["model_reasoning_effort=\"high\""] (butlast entries)) (values-of args "-c")))
      (is (= ["-future=true"] (values-of args "--config")))
      (is (= options (:provider-options req)))
      (is (= (plan options resumed?) (core/plan req)))
      (is (= prompt (:stdin (plan options resumed?))))
      (is (= (if resumed? [session-id "-"] ["-"])
             (vec (take-last (if resumed? 2 1) args))))
      (is (= (plan {} resumed?) (plan {:config-overrides []} resumed?))))))

(deftest raw-config-rejects-malformed-shapes-and-key-syntax
  (doseq [entries [nil false "foo=1" '("foo=1") [nil] [1] [""] ["foo"] ["=1"]
                   ["foo..bar=1"] [".foo=1"] ["foo.=1"] ["foo bar=1"]
                   ["\"foo\"=1"] ["foo.'bar'=1"] ["λ=1"] ["foo=bad\u0000value"]
                   [(str "foo=" (char 0xd800))]]]
    (is (= :invalid-input (error-kind #(plan {:config-overrides entries}))) (pr-str entries)))
  (is (= :invalid-input (error-kind #(core/plan (assoc base :config-overrides ["foo=1"])))))
  (let [req (assoc base :cwd "/missing/raw-config-dir"
                       :provider-options {:config-overrides ["future.valid=true"]})]
    (is (= req (request/validate-data req)))))

(deftest raw-config-rejects-duplicates-ancestors-and-native-alias-overlap
  (doseq [entries [["foo=1" "foo=2"] ["foo.bar=1" " foo.bar =2"]
                   ["foo=1" "foo.bar=2"] ["foo.bar=1" "foo=2"]
                   ["use_legacy_landlock=true" "features.use_legacy_landlock=false"]]]
    (let [error (try (plan {:config-overrides entries}) nil
                    (catch clojure.lang.ExceptionInfo e (ex-data e)))]
      (is (= :unsupported-configuration (:kind error)))
      (is (= :conflicting-option (:reason error)))
      (is (= [:provider-options :config-overrides 1] (:path error)))))
  (is (map? (plan {:config-overrides ["foo.bar=1" "foo.baz=2"]}))))

(deftest raw-config-respects-common-and-typed-ownership
  (doseq [entry ["model=other" "cwd=\"/tmp\"" "prompt=hidden" "session_id=other"
                 "thread_id=other" "json=false" "output_schema=other" "output_last_message=other"]]
    (is (= :unsupported-configuration (error-kind #(plan {:config-overrides [entry]}))) entry))
  (doseq [[options entry]
          [[{:sandbox "read-only"} "sandbox_mode=\"danger-full-access\""]
           [{:full-auto true} "sandbox_mode=\"workspace-write\""]
           [{:approval-policy "never"} "approval_policy=\"never\""]
           [{:reasoning-effort "high"} "model_reasoning_effort=\"low\""]
           [{:reasoning-summary "none"} "model_reasoning_summary=\"auto\""]
           [{:verbosity "low"} "model_verbosity=\"high\""]
           [{:web-search "disabled"} "web_search=\"live\""]
           [{:approve-for-me true} "approvals_reviewer=\"user\""]
           [{:approve-for-me true} "approval_policy=\"never\""]
           [{:dangerously-bypass-approvals-and-sandbox true} "permissions={}"]
           [{:sandbox "read-only"} "permissions.profile=\"open\""]
           [{:dangerously-bypass-hook-trust true} "bypass_hook_trust=false"]
           [{:oss true} "model_provider=other"]
           [{:oss true :local-provider "ollama"} "oss_provider=lmstudio"]
           [{:rollout-budget {:limit-tokens 100}} "features={other=true}"]
           [{:rollout-budget {:limit-tokens 100}} "features.rollout_budget.limit_tokens=200"]
           [{:enabled-features ["future"]} "features.future=false"]
           [{:disabled-features ["use_legacy_landlock"]} "use_legacy_landlock=true"]
           [{:worktree true} "features.worktrees=false"]]]
    (let [error (try (plan (assoc options :config-overrides [entry])) nil
                    (catch clojure.lang.ExceptionInfo e (ex-data e)))]
      (is (= :conflicting-option (:reason error)) (pr-str [options entry]))
      (is (vector? (:owner error)))
      (is (= [:provider-options :config-overrides 0] (:path error)))))
  (is (map? (plan {:config-overrides ["web_search=\"cached\"" "sandbox_mode=\"read-only\""]})))
  (doseq [[options owner] [[{:config-overrides ["model=other"]} [:model]]
                          [{:sandbox "read-only" :config-overrides ["permissions={}"]}
                           [:provider-options :sandbox]]]]
    (let [error (try (plan options) nil (catch clojure.lang.ExceptionInfo e (ex-data e)))]
      (is (= owner (:owner error)))))
  (is (map? (plan {:rollout-budget {:limit-tokens 100}
                   :enabled-features ["one"] :config-overrides ["features.other=true"]}))))

(deftest codex-fork-selects-a-distinct-native-command-and-source-positional
  (doseq [source [session-id (.toUpperCase session-id)] images [[] ["one.png" "two.png"]]]
    (let [options {:fork-from source :images images :profile "fixture" :approve-for-me true
                   :sandbox "workspace-write" :approval-policy "on-request"
                   :thread-source "fork-fixture" :rollout-budget {:limit-tokens 100}
                   :config-overrides ["features.other=true"]}
          req (assoc base :provider-options options :output-schema {"type" "null"})
          p (core/plan req)
          args (:argv p)
          native (merge {:prompt prompt :cwd cwd :output-schema {"type" "null"}} options)]
      (is (= ["exec" "--profile" "fixture" "--approve-for-me" "fork"] (subvec args 0 5)))
      (is (= (if (seq images) ["--" source "-"] [source "-"])
             (vec (take-last (if (seq images) 3 2) args))))
      (is (= images (values-of args "--image")))
      (is (= ["fork-fixture"] (values-of args "--thread-source")))
      (is (= ["{clajent:output-schema}"] (values-of args "--output-schema")))
      (is (= p (core/plan (request/native-request :codex native))))
      (is (= p (edn/read-string (pr-str p))))
      (is (= prompt (:stdin p)))))
  (is (present? (:argv (plan {:fork-from session-id :worktree true})) "--worktree")))

(deftest codex-fork-requires-an-exact-source-and-exclusive-selector
  (doseq [source [nil false 1 "named-thread" "" " " (str " " session-id)
                  (str/replace session-id "-" "") (str "urn:uuid:" session-id)
                  (java.util.UUID/fromString session-id)]]
    (let [error (try (plan {:fork-from source}) nil
                    (catch clojure.lang.ExceptionInfo e (ex-data e)))]
      (is (= :invalid-input (:kind error)))
      (is (= :exact-session-required (:reason error)))
      (is (= [:provider-options :fork-from] (:path error)))))
  (is (= :unsupported-configuration (error-kind #(plan {:fork-from session-id} true))))
  (is (= :unsupported-configuration
         (error-kind #(request/native-request :codex
                                              {:cwd cwd :prompt prompt :resume session-id :fork-from session-id}))))
  (is (= :invalid-input (error-kind #(core/plan (assoc base :fork-from session-id)))))
  (is (= :unsupported-configuration
         (error-kind #(core/plan (assoc base :provider :claude :provider-options {:fork-from session-id})))))
  (is (= :unsupported-configuration (error-kind #(plan {:config-overrides ["fork_from=other"]}))))
  (let [req (assoc base :cwd "/not-present/fork-dir" :provider-options {:fork-from session-id})]
    (is (= req (request/validate-data req)))))

(deftest toml-string-escapes-quote-backslash-and-control-characters
  (is (= "\"a\\\"b\\\\c\\u0001d\\ne\\u007f\"" (clajent.codex/toml-string "a\"b\\c\u0001d\ne\u007f")))
  (is (= "\"/tmp/x\"" (clajent.codex/toml-string "/tmp/x"))))
