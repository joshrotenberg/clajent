(ns clajent.cli-api-turns-test
  "The recipe turns that run as direct API calls on a tier with :engine :api,
  against clajent.rest-test's local HTTP double. No test reaches a real API or
  starts a provider CLI."
  (:require [clajent.cli-support :refer [cj!]]
            [clajent.cli.config :as config]
            [clajent.cli.receipts :as receipts]
            [clajent.cli.recipes :as recipes]
            [clajent.cli.runs :as runs]
            [clajent.cli.skills :as skills]
            [clajent.cli.turn :as turn]
            [clajent.cli-recall-test :refer [homes!]]
            [clajent.core]
            [clajent.http :as http]
            [clajent.rest :as rest]
            [clajent.rest-test :refer [api-key claude-ok codex-ok local with-api]]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

;;;; Engine

(deftest engine-and-api-settings-come-from-the-user-config
  (testing "a tier's own :engine, else its :default's when the tier is not configured"
    (let [c {:tiers {:default {:engine :api} :fast {:provider :claude} :strong {:engine :cli}}}]
      (is (= :api (config/engine c nil)))
      (is (= :api (config/engine c :default)))
      (is (= :api (config/engine c :unconfigured)))
      (is (= :cli (config/engine c :fast)) "a configured tier without :engine runs on the CLI")
      (is (= :cli (config/engine c :strong)))
      (is (= :cli (config/engine {} :default)))
      (is (= :invalid-config (:kind (error-data #(config/engine {:tiers {:default {:engine :rest}}} nil)))))))
  (testing ":api settings are checked, and prices read as BigDecimal"
    (is (= {:claude {:key-command ["k"]} :prices {"m" {:input 0.4M :output 3M}}}
           (config/api-settings {:api {:claude {:key-command ["k"]} :prices {"m" {:input 0.4 :output 3}}}})))
    (is (= {:prices {"m" {:input 0.4M :output 3M :cached-input 0.04M :long-context {:above 1000 :input 1M :output 6M}}}}
           (config/api-settings {:api {:prices {"m" {:input 0.4 :output 3 :cached-input 0.04
                                                      :long-context {:above 1000 :input 1 :output 6}}}}})))
    (is (= {} (config/api-settings {})))
    (doseq [bad [[] {:gemini {}} {:claude {:key "k"}} {:claude {:key-command "k"}} {:codex {:key-command []}}
                 {:prices {"m" {:input 1}}} {:prices {"m" {:input -1 :output 1}}} {:prices {:m {:input 1 :output 1}}}
                 {:prices {"m" {:input 1 :output 1 :extra 1}}}
                 {:prices {"m" {:input 1 :output 1 :long-context {:above -1 :input 1 :output 1}}}}]]
      (is (= :invalid-config (:kind (error-data #(config/api-settings {:api bad})))) (pr-str bad)))
    (is (= 2 (count (config/api-problems {:api {:prices []} :tiers {:default {:engine :fast}}})))))
  (testing "the key is the environment's, else what :key-command prints, else nil"
    (with-redefs [config/api-key-env (fn [p] (when (= :claude p) " sk-env \n"))]
      (is (= {:key "sk-env"} (config/api-key :claude {:claude {:key-command ["/bin/sh" "-c" "exit 1"]}}))))
    (with-redefs [config/api-key-env (constantly nil)]
      (is (= {:key "sk-from-command"} (config/api-key :codex {:codex {:key-command ["/bin/sh" "-c" "printf 'sk-from-command\\n'"]}})))
      (is (nil? (config/api-key :claude {})))))
  (testing "a command that fails, prints nothing or runs too long gives a problem without its output"
    (with-redefs [config/api-key-env (constantly nil)
                  config/key-command-timeout-ms 300]
      (doseq [[command problem] [[["/bin/sh" "-c" "echo secret-output; exit 3"] "exited with status 3"]
                                 [["/bin/sh" "-c" "printf '  \\n'; echo secret-output >&2"] "printed no key"]
                                 [["/bin/sh" "-c" "echo secret-output; exec sleep 5"] "did not finish in 300 ms"]
                                 [["/no/such/key-command-secret-output"] "failed"]]]
        (let [r (config/api-key :claude {:claude {:key-command command}})]
          (is (= [:problem] (keys r)) (pr-str command))
          (is (str/starts-with? (:problem r) (str ":api :claude :key-command " problem)) (pr-str r))
          (is (not (str/includes? (pr-str r) "secret-output")) "the command's output is not in the problem")))))
  (testing "a command runs once per process, even when it fails"
    (with-directory
      (fn [dir]
        (let [runs (io/file dir "runs.txt")
              command ["/bin/sh" "-c" (str "echo x >> '" runs "'; exit 1")]]
          (with-redefs [config/api-key-env (constantly nil)]
            (dotimes [_ 2] (config/api-key :claude {:claude {:key-command command}})))
          (is (= ["x"] (str/split-lines (slurp runs))))))))
  (testing "turns that ask at the same time share one run of the command"
    (with-directory
      (fn [dir]
        (let [runs (io/file dir "runs.txt")
              command ["/bin/sh" "-c" (str "echo x >> '" runs "'; sleep 0.5; echo sk-shared")]
              start (java.util.concurrent.CountDownLatch. 1)]
          (with-redefs [config/api-key-env (constantly nil)]
            (let [calls (doall (for [_ (range 4)]
                                 (future (.await start) (config/api-key :claude {:claude {:key-command command}}))))]
              (.countDown start)
              (is (= (repeat 4 {:key "sk-shared"}) (mapv deref calls)))))
          (is (= ["x"] (str/split-lines (slurp runs)))))))))

(defn- with-engine
  "Call (f server seen cli) with a user cj.edn in dir (config, an EDN map),
  read for tiers as well as for :engine and :api, the API key key (nil for
  none) in the environment, API turns sent to a local double answering with
  (reply request), and clajent.core/run!, the CLI path, recording its
  requests in cli and answering with cli-reply."
  [dir config key reply cli-reply f]
  (write! dir "user/cj.edn" (pr-str config))
  (let [cli (atom [])]
    (with-api reply
      (fn [server seen]
        (with-redefs [skills/config-dir (constantly (io/file dir "user"))
                      config/api-key-env (fn [p] (when (= :claude p) key))
                      turn/api-endpoint (fn [_] {:url (str (:url server) "/v1") :http local})
                      clajent.core/run! (fn [request & _] (swap! cli conj request) cli-reply)]
          (f server seen cli))))))

(defn- in-dir [dir f]
  (let [user-dir (System/getProperty "user.dir")]
    (try (System/setProperty "user.dir" dir) (f)
         (finally (System/setProperty "user.dir" user-dir)))))

(def ^:private contact
  "{\"type\": \"object\", \"required\": [\"name\"], \"properties\": {\"name\": {\"type\": \"string\"}}}")

(defn- prompt-of [request] (get-in request [:body "messages" 0 "content"]))

(defn- extract-file [request] (second (re-find #"Document: (\S+)" (str (prompt-of request)))))

(def ^:private api-tier
  {:tiers {:default {:provider :claude :model "test-model" :engine :api}}
   :api {:prices {"test-model" {:input 1 :output 2}}}})

(defn- fell-back?
  "Whether warnings say that tier :default asked for the API engine but ran
  through the CLI because of why."
  [warnings why]
  (some #(and (str/starts-with? % "Tier :default has :engine :api, but ")
              (str/includes? % why)
              (str/ends-with? % "so its turns without tools ran through the provider CLI"))
        warnings))

(deftest extract-turns-run-as-api-calls-on-an-api-tier
  (recipes/load-recipe! (str (skills/source-root) "/recipes/extract.clj"))
  (with-directory
    (fn [dir]
      (let [main @(ns-resolve 'cj.recipes.extract '-main)
            extract (fn [opts] (in-dir dir #(main (merge {:schema "contact.json" :concurrency 1 :tier :default
                                                          :provider :claude :model "test-model"}
                                                         opts))))]
        (write! dir "contact.json" contact)
        (write! dir "a.txt" "Text of a.txt")
        (write! dir "b.txt" "Text of b.txt")
        (testing "each file is one API call with the strict schema as its output format, checked as before"
          (with-engine dir api-tier api-key
            (fn [request] (claude-ok (if (= "a.txt" (extract-file request)) {"name" "Ada"} {"name" 7})))
            {:status :completed}
            (fn [_ seen cli]
              (let [result (extract {:file ["a.txt" "b.txt"]})
                    [a b] (:results result)
                    strict ((deref (ns-resolve 'cj.recipes.extract 'strict)) (json/read-str contact))]
                (is (empty? @cli) "no CLI turn")
                (is (= 2 (count @seen)))
                (is (= strict (get-in (first @seen) [:body "output_config" "format" "schema"]) (:schema result)))
                (is (str/includes? (prompt-of (first @seen)) "<document>\nText of a.txt\n</document>"))
                (is (= {:file "a.txt" :status :accepted :data {"name" "Ada"} :provider :claude :hooks :off
                        :cost-usd 0.0014M}
                       a))
                (is (= [:rejected [{:path ["name"] :problem "expected string"}]] [(:status b) (:problems b)])
                    "data that does not match the schema is rejected")
                (is (= {:mode :api :capabilities #{}} (:context result)))
                (is (= 0.0028M (:cost-usd result)))
                (is (not (fell-back? (:warnings result) "")))
                (is (not (str/includes? (pr-str result) api-key)))))))
        (testing "a budget caps max_tokens at what the turn's share can pay for, and is spent exactly"
          (with-engine dir api-tier api-key (fn [_] (claude-ok {"name" "Ada"})) {:status :completed}
            (fn [_ seen _]
              (let [result (extract {:file ["a.txt"] :budget-usd 0.01})
                    sent (:body (first @seen))
                    expected (rest/budget-max-tokens {:prompt (prompt-of (first @seen))
                                                      :output-schema (get-in sent ["output_config" "format" "schema"])}
                                                     {:input 1 :output 2} 0.01M rest/default-max-tokens)]
                (is (< 1000 expected rest/default-max-tokens))
                (is (= expected (get sent "max_tokens")))
                (is (= {:limit 0.01M :spent 0.0014M} (:budget result)))
                (is (empty? (:warnings result)))))))
        (testing "a budget too small for the input starts no call"
          (with-engine dir api-tier api-key (fn [_] (claude-ok {"name" "Ada"})) {:status :completed}
            (fn [_ seen _]
              (let [result (extract {:file ["a.txt"] :budget-usd 0.001})]
                (is (empty? @seen))
                (is (= [:failed :budget] [(get-in result [:results 0 :status]) (get-in result [:results 0 :error :kind])]))))))
        (testing "a model with no price runs through the CLI, so the budget is not bypassed, and the result says why"
          (with-engine dir (update api-tier :api dissoc :prices) api-key (fn [_] (claude-ok {"name" "Ada"}))
            {:status :completed :data {"name" "Ada"} :cost-usd 0.002M}
            (fn [_ seen cli]
              (let [result (extract {:file ["a.txt" "b.txt"] :budget-usd 1})]
                (is (empty? @seen) "no API call")
                (is (= 2 (count @cli)))
                (is (= {:limit 1M :spent 0.004M} (:budget result)))
                (is (fell-back? (:warnings result) "no price is known for test-model; give one under :api :prices"))
                (is (= 1 (count (filter #(str/starts-with? % "Tier :default") (:warnings result))))
                    "said once, not once per file")
                (is (not-any? :warnings (:results result)))))))
        (testing "429 and 529 fail with :capacity, and a usage limit stops the run"
          (doseq [status [429 529]]
            (with-engine dir api-tier api-key (fn [_] {:status status :body {"error" {"type" "x" "message" "busy"}}}) {}
              (fn [_ _ _]
                (is (= :capacity (get-in (extract {:file ["a.txt"]}) [:results 0 :error :kind]))))))
          (with-engine dir api-tier api-key
            (fn [_] {:status 402 :body {"type" "error" "error" {"type" "billing_error" "message" "Billing"}}}) {}
            (fn [_ seen _]
              (let [result (extract {:file ["a.txt" "b.txt"]})]
                (is (= 1 (count @seen)))
                (is (= [:interrupted :not-started] (mapv :status (:results result))))
                (is (= :interrupted (:status result)))))))
        (testing "a refusal fails the file with :refused"
          (with-engine dir api-tier api-key
            (fn [_] {:body {"content" [] "stop_reason" "refusal" "stop_details" {"category" "cyber"}}}) {}
            (fn [_ _ _]
              (let [row (get-in (extract {:file ["a.txt"]}) [:results 0])]
                (is (= [:failed :refused "cyber"] [(:status row) (get-in row [:error :kind]) (get-in row [:error :category])]))
                (is (not (contains? row :data)))))))
        (testing "without an API key the turns run through the CLI, and the result names the variable"
          (with-engine dir api-tier nil (fn [_] (claude-ok {"name" "Ada"})) {:status :completed :data {"name" "Ada"}}
            (fn [_ seen cli]
              (let [result (extract {:file ["a.txt"]})]
                (is (empty? @seen))
                (is (= 1 (count @cli)))
                (is (= [] (get-in (first @cli) [:provider-options :tools])))
                (is (= :hermetic (get-in (first @cli) [:context :mode])))
                (is (= :attached (get-in result [:results 0 :hooks])))
                (is (fell-back? (:warnings result) "ANTHROPIC_API_KEY is not set and :api :claude :key-command is not given"))))))
        (testing "a key command that fails, prints nothing or runs too long sends the turns to the CLI"
          (with-redefs [config/key-command-timeout-ms 300]
            (doseq [[command why] [[["/bin/sh" "-c" "echo extract-secret; exit 4"] "exited with status 4"]
                                   [["/bin/sh" "-c" "printf ''"] "printed no key"]
                                   [["/bin/sh" "-c" "echo extract-secret; exec sleep 5"] "did not finish in 300 ms"]]]
              (with-engine dir (assoc-in api-tier [:api :claude :key-command] command) nil
                (fn [_] (claude-ok {"name" "Ada"})) {:status :completed :data {"name" "Ada"}}
                (fn [_ seen cli]
                  (let [result (extract {:file ["a.txt"]})]
                    (is (empty? @seen) (pr-str command))
                    (is (= 1 (count @cli)) (pr-str command))
                    (is (= :accepted (get-in result [:results 0 :status])))
                    (is (fell-back? (:warnings result) (str ":api :claude :key-command " why)) (pr-str (:warnings result)))
                    (is (not (str/includes? (pr-str result) "extract-secret")))))))))
        (testing "--provider that drops the tier's :model runs through the CLI, and the result says so"
          (with-engine dir api-tier api-key (fn [_] (claude-ok {}))
            {:status :completed :data {"name" "Ada"}}
            (fn [_ seen cli]
              (let [result (extract {:file ["a.txt"] :provider :codex :model nil})]
                (is (empty? @seen))
                (is (= 1 (count @cli)))
                (is (nil? (:model (first @cli))))
                (is (fell-back? (:warnings result) "the turn names no :model"))))))
        (testing "a model id that is a CLI alias has no price, and runs through the CLI"
          (with-engine dir (assoc-in api-tier [:tiers :default :model] "sonnet") api-key (fn [_] (claude-ok {}))
            {:status :completed :data {"name" "Ada"}}
            (fn [_ seen cli]
              (let [result (extract {:file ["a.txt"] :model nil})]
                (is (empty? @seen))
                (is (= 1 (count @cli)))
                (is (fell-back? (:warnings result) "no price is known for sonnet"))))))
        (testing "an OpenAI model has no built-in price: without :api :prices a Codex tier runs through the CLI"
          (with-engine dir (assoc-in api-tier [:tiers :default :provider] :codex) api-key (fn [_] (codex-ok {}))
            {:status :completed :data {"name" "Ada"}}
            (fn [_ seen cli]
              (let [result (extract {:file ["a.txt"] :provider :codex :model "gpt-5"})]
                (is (empty? @seen))
                (is (= [:codex "gpt-5"] ((juxt :provider :model) (first @cli))))
                (is (= :accepted (get-in result [:results 0 :status])))
                (is (fell-back? (:warnings result) "no price is known for gpt-5; give one under :api :prices"))))))
        (testing "a tier on the CLI engine runs through the CLI, without a warning"
          (with-engine dir (assoc-in api-tier [:tiers :default :engine] :cli) api-key (fn [_] (claude-ok {})) {:status :completed}
            (fn [_ seen cli]
              (let [result (extract {:file ["a.txt"]})]
                (is (empty? @seen))
                (is (= 1 (count @cli)))
                (is (not (fell-back? (:warnings result) "")))))))
        (testing "a project's .cj/cj.edn cannot turn the API engine on"
          (write! dir ".cj/cj.edn" (pr-str api-tier))
          (try
            (with-engine dir (update api-tier :tiers update :default dissoc :engine) api-key (fn [_] (claude-ok {}))
              {:status :completed}
              (fn [_ seen cli]
                (let [result (extract {:file ["a.txt"]})]
                  (is (empty? @seen))
                  (is (= 1 (count @cli)))
                  (is (not (fell-back? (:warnings result) ""))))))
            (finally (.delete (io/file dir ".cj/cj.edn")))))))))

(deftest recall-runs-its-summary-as-an-api-call
  (recipes/load-recipe! (str (skills/source-root) "/recipes/recall.clj"))
  (with-directory
    (fn [dir]
      (let [recall! @(ns-resolve 'cj.recipes.recall 'recall!)
            summary {"summary" "Parser tests pass." "decisions" [] "open_threads" [] "findings" []}
            ctx (homes! dir)
            run (fn [fragment opts]
                  (recall! dir ctx {:query ["parser"] :limit 10}
                           (merge {:fragment fragment :tier :default :store {:root (str dir "/context")}} opts)))]
        (testing "Codex: the Responses API with nothing stored, so the turn is not in the archive it reads"
          (with-engine dir (assoc-in api-tier [:tiers :default :provider] :codex) nil (fn [_] (codex-ok summary)) {}
            (fn [_ seen cli]
              (with-redefs [config/api-key-env (fn [p] (when (= :codex p) api-key))]
                (let [result (run {:provider :codex :model "test-model"} {:budget (turn/budget 1)})
                      sent (:body (first @seen))]
                  (is (empty? @cli))
                  (is (false? (get sent "store")))
                  (is (= @(ns-resolve 'cj.recipes.recall 'schema) (get-in sent ["text" "format" "schema"])))
                  (is (str/includes? (get sent "input") "searched for: parser"))
                  (is (= [:completed summary :off] [(:status result) (:recall result) (:hooks result)]))
                  (is (= {:mode :api :capabilities #{}} (:context result)))
                  (is (= 0.0014M (:cost-usd result)))
                  (is (= {:limit 1M :spent 0.0014M} (:budget result)))
                  (is (not-any? #(str/includes? % "Codex reports no cost") (:warnings result))
                      "a priced Codex API turn is within the budget"))))))
        (testing "without a key the summary runs through the CLI, and :warnings says why"
          (with-engine dir api-tier nil (fn [_] (claude-ok summary)) {:status :completed :data summary}
            (fn [_ seen cli]
              (let [result (run {:provider :claude :model "test-model"} {})]
                (is (empty? @seen))
                (is (= 1 (count @cli)))
                (is (= [:completed summary] [(:status result) (:recall result)]))
                (is (fell-back? (:warnings result) "ANTHROPIC_API_KEY is not set"))))))
        (testing "receipts record the API turn, without the key"
          (with-engine dir api-tier api-key (fn [_] (claude-ok summary)) {}
            (fn [_ _ _]
              (let [out (java.io.StringWriter.)
                    result (receipts/with-receipts out #(run {:provider :claude :model "test-model"} {}))
                    rs (receipts/parse (str out))]
                (is (= :completed (:status result)))
                (is (= [:start :finish] (mapv :cj/receipt rs)))
                (is (= {:provider :claude :model "test-model" :engine :api :tier :default}
                       (select-keys (first rs) [:provider :model :engine :tier])))
                (is (= {} (get-in (first rs) [:envelope :providers])))
                (is (= :completed (:status (second rs))))
                (is (apply = (map :turn-id rs)))
                (is (not (str/includes? (str out) api-key)))))))))))

(defn- findings [k]
  {"findings" [{"claim" (str "Claim " k ".")
                "sources" [{"url" (str "https://example.com/" k) "title" (str "Page " k) "quote" (str "Quote " k)}]}]
   "gaps" [] "caveats" []})

(deftest research-keeps-the-key-out-of-its-durable-journal
  (recipes/load-recipe! (str (skills/source-root) "/recipes/research.clj"))
  (with-directory
    (fn [dir]
      (write! dir "user/cj.edn" (pr-str api-tier))
      (with-api (fn [{:keys [body]}]
                  (let [prompt (get-in body ["messages" 0 "content"])]
                    (if (str/starts-with? prompt "Plan web research")
                      (claude-ok {"sub_questions" ["What is A?" (str "What is B? " api-key)]})
                      (claude-ok {"answer" (str "Both. " api-key) "agreements" [] "conflicts" []
                                  "sources" ["https://example.com/a"] "caveats" [] "confidence" "medium"
                                  api-key {"nested" (str "value " api-key)}}))))
        (fn [server seen]
          (let [cli (atom [])
                result (with-redefs [runs/root (constantly (str dir "/runs"))
                                     skills/config-dir (constantly (io/file dir "user"))
                                     config/api-key-env (fn [p] (when (= :claude p) api-key))
                                     turn/api-endpoint (fn [_] {:url (str (:url server) "/v1") :http local})
                                     clajent.core/run! (fn [request & _]
                                                         (swap! cli conj request)
                                                         {:status :completed :cost-usd 0.1M
                                                          :data (findings (if (str/includes? (:prompt request) "What is A?") "a" "b"))})]
                         (cj! dir "run" "research" "--durable" "is" "x" "fast" "--concurrency" "1" "--no-verify"))
                journal (str/join "\n" (for [f (file-seq (io/file dir "runs")) :when (.isFile f)] (slurp f)))
                out (edn/read-string (:out result))]
            (is (= 2 (count @seen)) "the plan and the synthesis were API calls")
            (is (= 2 (count @cli)) "the branches ran through the CLI")
            (is (= :completed (:status out)))
            (is (= :api (get-in out [:plan :context :mode])))
            (is (= "Both. [redacted]" (get-in out [:answer "answer"])))
            (is (str/includes? journal "[redacted]") "the journal holds the turns' data")
            (is (not (str/includes? journal api-key)) "the journal does not hold the key")
            (is (not (str/includes? (str (:out result) (:err result)) api-key)))
            (is (not-any? #(str/includes? (pr-str %) api-key) @cli) "nor do the branch requests")))))))
