(ns clajent.request-test
  (:require [clajent.core :as core]
            [clajent.internal.request :as request]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def cwd (.getAbsolutePath (java.io.File. ".")))
(def prompt "--leading-flag\nReview λ and 日本語.\n$(not-a-command) `literal`")
(def schema {"type" "object" "properties" {"revision" {"type" "string"}}})
(def codex-session-id "c5bcce9c-3562-4d6f-b665-447d9b410333")
(defn base [provider] {:provider provider :prompt prompt :cwd cwd})
(defn error-data [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))
(defn pairs [argv] (set (map vec (partition 2 1 argv))))

(deftest prepared-invocation-validates-host-input-and-typed-request
  (let [req (assoc (base :codex) :session {:provider :codex :id "opaque-id"})
        argv ["exec" "resume" "opaque-id" "--json" "--output-last-message" "{clajent:last-message}" "-"]
        secret "private-prepared-environment-value"
        launch {:argv argv :env {"ONE" secret "EMPTY" ""}}
        p (core/plan-prepared req launch)]
    (is (= argv (:argv p)))
    (is (= ["EMPTY" "ONE"] (:env p)))
    (is (not (str/includes? (pr-str p) secret)))
    (is (= :exact-session-required (:reason (error-data #(core/plan req)))))
    (doseq [[bad-req bad-launch path]
            [[req (assoc launch :env {"A=B" secret}) [:launch :env]]
             [req (assoc launch :env {"ONE" (str secret "\u0000")}) [:launch :env]]
             [req (dissoc launch :env) [:launch :env]]
             [req (assoc launch :argv ["bad\u0000argument"]) [:launch :argv]]
             [req (assoc launch :argv ["exec" "--json" "-"]) [:launch :argv]]
             [req (update launch :argv into ["--output-last-message" "/other"]) [:launch :argv]]
             [(assoc req :output-schema {}) launch [:launch :argv]]
             [(assoc req :context {:mode :hermetic}) launch [:context]]
             [(assoc-in req [:session :id] "-option") launch [:session :id]]
             [(assoc req :provider-options {:unsupported true}) launch [:provider-options]]]]
      (let [e (try (core/start-prepared! bad-req bad-launch) nil
                   (catch clojure.lang.ExceptionInfo e e))]
        (is (= path (:path (ex-data e))))
        (is (not (str/includes? (str (ex-message e) (ex-data e)) secret)))))
    (is (= ["--print" "" "--tag" "one" "--tag" "two"]
           (:argv (core/plan-prepared (base :claude)
                                      {:argv ["--print" "" "--tag" "one" "--tag" "two"] :env {}}))))))

(deftest four-explicit-invocation-cases
  (doseq [provider [:claude :codex]
          resumed? [false true]]
    (testing (str provider " resume=" resumed?)
      (let [session-id (if (= provider :codex) codex-session-id "exact-session-id")
            native (case provider
                     :claude {:tools ["Read" "Grep"] :permission-mode "dontAsk" :max-turns 2}
                     :codex {:sandbox "read-only" :approval-policy "never"})
            req (cond-> (assoc (base provider) :model "explicit-model" :output-schema schema
                               :provider-options native :metadata {:caller :test})
                  resumed? (assoc :session {:provider provider :id session-id}))
            p (request/plan req {:binary "/test/path with spaces/agent"})
            ps (pairs (:argv p))]
        (is (= prompt (:stdin p)))
        (is (= cwd (:cwd p)))
        (is (= "/test/path with spaces/agent" (:executable p)))
        (is (not-any? #(= prompt %) (:argv p)))
        (is (not-any? #(= ":caller" %) (:argv p)))
        (is (contains? ps ["--model" "explicit-model"]))
        (case provider
          :claude
          (do
            (is (= ["--print" "--output-format" "stream-json" "--verbose"]
                   (subvec (:argv p) 0 4)))
            (is (= resumed? (contains? ps ["--resume" "exact-session-id"])))
            (is (contains? ps ["--tools" "Read,Grep"]))
            (is (contains? ps ["--permission-mode" "dontAsk"]))
            (is (contains? ps ["--max-turns" "2"]))
            (is (contains? ps ["--json-schema" (json/write-str schema)]))
            (is (= [] (:artifacts p))))
          :codex
          (do
            (is (= (if resumed? ["exec" "resume"] ["exec"])
                   (subvec (:argv p) 0 (if resumed? 2 1))))
            (is (= (if resumed? [session-id "-"] ["-"])
                   (vec (take-last (if resumed? 2 1) (:argv p)))))
            (is (contains? ps ["-c" "sandbox_mode=\"read-only\""]))
            (is (contains? ps ["-c" "approval_policy=\"never\""]))
            (is (contains? ps ["--output-last-message" "{clajent:last-message}"]))
            (is (contains? ps ["--output-schema" "{clajent:output-schema}"]))
            (is (= [{:id :last-message :placeholder "{clajent:last-message}"}
                    {:id :output-schema :placeholder "{clajent:output-schema}"
                     :content (json/write-str schema)}]
                   (:artifacts p)))))
        (is (= p (edn/read-string (pr-str p))))))))

(deftest absent-options-use-native-defaults
  (is (= ["--print" "--output-format" "stream-json" "--verbose"]
         (:argv (request/plan (base :claude)))))
  (is (= ["exec" "--json" "--output-last-message" "{clajent:last-message}" "-"]
         (:argv (request/plan (base :codex)))))
  (is (contains? (pairs (:argv (request/plan (assoc (base :claude) :provider-options {:tools []}))))
                 ["--tools" ""])))

(deftest malformed-data-and-unsupported-options-are-rejected
  (doseq [bad [nil []
               (dissoc (base :claude) :provider)
               (assoc (base :claude) :prompt " \n ")
               (assoc (base :claude) :prompt 42)
               (assoc (base :claude) :cwd "relative")
               (assoc (base :claude) :typo true)
               (assoc (base :claude) :model nil)
               (assoc (base :claude) :model "--help")
               (assoc (base :claude) :session nil)
               (assoc (base :claude) :session {:provider :codex :id "s"})
               (assoc (base :claude) :session {:provider :claude :id "--latest"})
               (assoc (base :claude) :session {:provider :claude :id "s" :latest true})
               (assoc (base :claude) :metadata {:callback identity})
               (assoc (base :claude) :metadata [])
               (assoc (base :claude) :output-schema {"x" ##NaN})
               (assoc (base :claude) :output-schema {'type "object"})
               (assoc (base :claude) :output-schema {:type "object" "type" "array"})
               (assoc (base :claude) :output-schema nil)
               (assoc (base :claude) :output-schema {"x" 1/2})
               (assoc (base :claude) :provider-options nil)
               (assoc (base :claude) :provider-options {:tools "Read"})
               (assoc (base :claude) :provider-options {:tools ["Read,Grep"]})
               (assoc (base :claude) :provider-options {:permission-mode :plan})
               (assoc (base :claude) :provider-options {:max-turns 0})]]
    (is (= :invalid-input (:kind (error-data #(request/plan bad)))) (pr-str bad)))
  (let [error (try (request/plan (dissoc (base :claude) :cwd)) nil
                   (catch clojure.lang.ExceptionInfo e e))]
    (is (= ":cwd is required: an absolute directory" (ex-message error)))
    (is (= {:path [:cwd] :kind :invalid-input} (ex-data error))))
  (doseq [bad [(assoc (base :claude) :provider :unknown)
               (assoc (base :claude) :provider-options {:sandbox "read-only"})
               (assoc (base :claude) :provider-options {:permission-mode "default"})
               (assoc (base :claude) :provider-options {:model "conflict"})
               (assoc (base :codex) :provider-options {:approval-policy "on-failure"})
               (assoc (base :codex) :provider-options {:sandbox "unknown"})]]
    (is (= :unsupported-configuration (:kind (error-data #(request/plan bad))))))
  (doseq [timeout [nil 0 -1 1.5 "100" 9223372036854775808N]
          k [:timeout-ms :idle-timeout-ms]]
    (is (= :invalid-input
           (:kind (error-data #(request/validate-data (assoc (base :codex) k timeout)))))))
  (doseq [execution [nil {:typo true} {:binary nil} {:binary ""} {:on-event :keyword}
                     {:retain-events nil} {:retain-events 0} {:retain-events -1}
                     {:retain-events 1.5} {:retain-events "10"} {:retain-events 10001}
                     {:frame-limit-bytes nil} {:frame-limit-bytes 1023} {:frame-limit-bytes 1.5}
                     {:frame-limit-bytes "1048576"} {:frame-limit-bytes (inc (* 256 1024 1024))}
                     {:interrupt-grace-ms nil} {:interrupt-grace-ms -1} {:interrupt-grace-ms 1.5}
                     {:interrupt-grace-ms 60001}
                     {:track-descendants? nil} {:track-descendants? "true"}]]
    (is (= :invalid-input (:kind (error-data #(request/plan (base :claude) execution)))))))

(deftest keyword-schema-keys-and-values-are-written-as-strings
  (let [keyword-schema {:type :object :required [:revision :review/verdict]
                        :properties {:revision {"type" "string"}
                                     :review/verdict {:enum [:pass "fail" 1 nil true]}}}
        string-schema {"type" "object" "required" ["revision" "review/verdict"]
                       "properties" {"revision" {"type" "string"}
                                     "review/verdict" {"enum" ["pass" "fail" 1 nil true]}}}]
    (is (= string-schema (request/output-schema keyword-schema)))
    (is (= schema (request/output-schema schema)))
    (doseq [provider [:claude :codex]]
      (let [req (assoc (base provider) :output-schema keyword-schema)
            p (request/plan req)
            written (case provider
                      :claude (nth (:argv p) (inc (.indexOf ^java.util.List (:argv p) "--json-schema")))
                      :codex (:content (first (filter #(= :output-schema (:id %)) (:artifacts p)))))]
        (is (= req (request/validate-data req)))
        (is (= string-schema (json/read-str written))))))
  (is (= {:kind :invalid-input :path [:output-schema] :key "type"}
         (error-data #(request/plan (assoc (base :claude) :output-schema {:type "object" "type" "array"})))))
  (is (= {:kind :invalid-input :path [:output-schema] :key "a/b"}
         (error-data #(request/plan (assoc (base :codex) :output-schema {"properties" {:a/b {} "a/b" {}}}))))))

(deftest retain-events-is-host-only
  (doseq [provider [:claude :codex] n [1 10000]]
    (is (= (request/plan (base provider)) (request/plan (base provider) {:retain-events n})))))

(deftest interrupt-grace-is-host-only
  (doseq [provider [:claude :codex] n [0 2000 60000]]
    (is (= (request/plan (base provider)) (request/plan (base provider) {:interrupt-grace-ms n})))))

(deftest validation-data-does-not-require-existing-directory
  (let [req (assoc (base :codex) :cwd "/does-not-exist/clajent-fixture")]
    (is (= req (request/validate-data req)))
    (is (= :invalid-input (:kind (error-data #(request/validate req))))))
  (let [req (assoc (base :codex) :metadata {:tags #{:review} :value nil :symbol 'x :ratio 1/2}
                   :output-schema false :timeout-ms 100)]
    (is (= req (request/validate req)))
    (is (= req (edn/read-string (pr-str req))))))

(deftest native-options-map-without-silent-coercion
  (doseq [provider [:claude :codex]]
    (let [schema-key (if (= provider :claude) :json-schema :output-schema)
          session-id (if (= provider :codex) codex-session-id "session-123")
          native {:prompt prompt :cwd cwd :model "chosen-model" :resume session-id
                  :timeout-ms 100 :metadata {:caller true} schema-key schema}
          req (request/native-request provider native)]
      (is (= {:provider provider :prompt prompt :cwd cwd :model "chosen-model"
              :session {:provider provider :id session-id} :output-schema schema
              :timeout-ms 100 :metadata {:caller true} :provider-options {}}
             req))
      (is (= :unsupported-configuration
             (:kind (error-data #(request/native-request provider (assoc native :session "duplicate"))))))))
  (is (= {:tools [] :permission-mode "plan" :max-turns 1}
         (:provider-options (request/native-request :claude {:prompt prompt :cwd cwd
                                                             :tools [] :permission-mode "plan" :max-turns 1}))))
  (is (= {:sandbox "read-only" :approval-policy "never"}
         (:provider-options (request/native-request :codex {:prompt prompt :cwd cwd
                                                            :sandbox "read-only" :approval-policy "never"}))))
  (is (= :invalid-input
         (:kind (error-data #(request/native-request :codex {:prompt prompt :cwd cwd :resume nil}))))))

(deftest exact-codex-session-uuids-preserve-case
  (let [v7 "019a12e2-3f87-7abc-8def-0123456789ab"]
    (doseq [id [codex-session-id (str/upper-case codex-session-id) v7 (str/upper-case v7)]]
      (doseq [explicit-options? [false true]]
        (let [req (cond-> (assoc (base :codex) :session {:provider :codex :id id})
                    explicit-options? (assoc :provider-options {}))]
          (is (= req (request/validate-data req)))
          (is (= [id "-"] (vec (take-last 2 (:argv (core/plan req))))))))
      (let [native (request/native-request :codex {:prompt prompt :cwd cwd :resume id})]
        (is (= {:provider :codex :id id} (:session native)))
        (is (= [id "-"] (vec (take-last 2 (:argv (core/plan native))))))))))

(deftest ambiguous-codex-session-selectors-fail-before-planning
  (let [expected {:kind :invalid-input :path [:session :id] :reason :exact-session-required}
        invalid-ids [nil false 7 :session (java.util.UUID/fromString codex-session-id)
                     "" " " "exact-session-id" "--last" "1-1-1-1-1"
                     (str/replace codex-session-id "-" "")
                     (str "urn:uuid:" codex-session-id)
                     (str "{" codex-session-id "}")
                     (str "[" codex-session-id "]")
                     (str " " codex-session-id) (str codex-session-id " ")
                     (str "\t" codex-session-id) (str codex-session-id "\n")
                     (str codex-session-id "\u0000")
                     (str/replace codex-session-id "-" "_")
                     (str "g" (subs codex-session-id 1))]]
    (doseq [id invalid-ids]
      (doseq [explicit-options? [false true]
              validate [core/plan request/validate-data]]
        (let [req (cond-> (assoc (base :codex) :session {:provider :codex :id id})
                    explicit-options? (assoc :provider-options {}))]
          (is (= expected (error-data #(validate req))) (pr-str [id explicit-options?]))))
      (is (= expected
             (error-data #(request/native-request :codex {:prompt prompt :cwd cwd :resume id})))
          (pr-str id)))
    (is (= expected
           (error-data #(request/validate-data
                         (assoc (base :codex) :session {:provider :codex})))))
    (is (= expected
           (error-data #(core/plan
                         (assoc (base :codex) :cwd "/missing-clajent-exact-session-dir"
                                :session {:provider :codex :id "named-session"})))))))

(deftest claude-session-strings-retain-their-existing-contract
  (let [req (assoc (base :claude) :session {:provider :claude :id "named-session"})
        native (request/native-request :claude {:prompt prompt :cwd cwd :resume "named-session"})]
    (is (= req (request/validate-data req)))
    (is (= (:session req) (:session native)))
    (is (contains? (pairs (:argv (core/plan req))) ["--resume" "named-session"]))
    (is (= (:argv (core/plan req)) (:argv (core/plan native))))))
