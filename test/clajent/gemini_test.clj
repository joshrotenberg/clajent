(ns clajent.gemini-test
  "Gemini CLI as a one-turn provider, against the Python double in
  test/fixtures/gemini.py."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [clajent.core :as core]
            [clajent.internal.provider :as provider]
            [clajent.process-test :refer [with-fixture wait-ready!]]
            [clajent.python-fixtures :as python]))

(def binary (python/fixture "gemini.py"))
(def session-id "38aa0d32-cedf-495f-b0df-907e0fcc149c")

(defn request [cwd & [more]]
  (merge {:provider :gemini :cwd cwd :prompt "--leading-flag\nUnicode: λ café 🦀"} more))

(defn run [cwd & [more opts]]
  (core/run! (request cwd more) (merge {:binary binary} opts)))

(defn seen [cwd]
  (json/read-str (slurp (io/file cwd "seen.json"))))

(defn error-data [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))

(deftest plan-describes-a-headless-stream-json-turn
  (let [plan (core/plan (request "/"))]
    (is (= {:provider :gemini :executable "gemini" :cwd "/" :artifacts []
            :argv ["--output-format" "stream-json"]
            :stdin "--leading-flag\nUnicode: λ café 🦀"}
           plan)))
  (is (= ["--output-format" "stream-json" "--model" "gemini-3-flash-preview"
          "--resume" session-id
          "--approval-mode" "plan" "--sandbox" "--skip-trust"
          "--policy=/p/one.toml" "--policy=--looks-like-a-flag"
          "--admin-policy=/p/admin" "--include-directories=/srv/other"
          "--extensions=one" "--allowed-mcp-server-names=docs"]
         (:argv (core/plan (request "/" {:model "gemini-3-flash-preview"
                                         :session {:provider :gemini :id session-id}
                                         :provider-options
                                         {:approval-mode "plan" :sandbox true :skip-trust true
                                          :policy ["/p/one.toml" "--looks-like-a-flag"]
                                          :admin-policy ["/p/admin"]
                                          :include-directories ["/srv/other"]
                                          :extensions ["one"]
                                          :allowed-mcp-server-names ["docs"]}})))))
  (testing "false and empty values add nothing; a new session takes a chosen id"
    (is (= ["--output-format" "stream-json" "--session-id" session-id]
           (:argv (core/plan (request "/" {:provider-options {:sandbox false :skip-trust false :policy []
                                                              :session-id session-id}})))))))

(deftest options-and-sessions-are-validated-before-launch
  (doseq [options [{:approval-mode "never"} {:approval-mode :plan} {:sandbox "yes"} {:skip-trust 1}
                   {:session-id "latest"} {:policy "one.toml"} {:policy ["a,b"]} {:policy [""]}
                   {:include-directories [:dir]} {:extensions ["x\u0000"]}]]
    (is (= :invalid-input (:kind (error-data #(core/plan (request "/" {:provider-options options})))))
        (pr-str options)))
  (doseq [options [{:yolo true} {:permission-mode "plan"} {:model "other"}]]
    (is (= :unsupported-configuration
           (:kind (error-data #(core/plan (request "/" {:provider-options options})))))
        (pr-str options)))
  (testing "a session is one UUID, never latest or an index"
    (doseq [id ["latest" "5" "name"]]
      (is (= {:kind :invalid-input :path [:session :id] :reason :exact-session-required}
             (error-data #(core/plan (request "/" {:session {:provider :gemini :id id}})))))))
  (testing "a resumed turn cannot also choose a new session id"
    (is (= :conflicting-option
           (:reason (error-data #(core/plan (request "/" {:session {:provider :gemini :id session-id}
                                                          :provider-options {:session-id session-id}})))))))
  (testing "no native structured output, and no hermetic rules yet"
    (is (false? (get-in (provider/get :gemini) [:capabilities :structured-output])))
    (is (= {:kind :unsupported-configuration :path [:output-schema] :provider :gemini
            :reason :no-structured-output}
           (error-data #(core/plan (request "/" {:output-schema {:type "object"}})))))
    (is (= {:kind :unsupported-configuration :path [:context :mode] :provider :gemini}
           (error-data #(core/plan (request "/" {:context {:mode :hermetic}})))))
    (is (= {:mode :ambient} (:context (core/plan (request "/" {:context {:mode :ambient}})))))))

(deftest a-turn-completes-with-text-session-and-usage
  (with-fixture [cwd {"chunks" ["FO" "UR"]}]
    (let [events (atom [])
          result (run cwd {:model "gemini-3-flash-preview"} {:on-event #(swap! events conj %) :retain-events 10})]
      (is (= :completed (:status result)) (pr-str (:error result)))
      (is (= "FOUR" (:text result)))
      (is (= :gemini (:provider result)))
      (is (= {:provider :gemini :id "7d1f0c52-4a51-4a0e-9d57-0d4b8f6a2c11"} (:session result)))
      (is (= {:input-tokens 100 :output-tokens 5 :cached-input-tokens 40 :total-tokens 120} (:usage result)))
      (is (nil? (:cost-usd result)))
      (is (nil? (:context-size result)))
      (is (nil? (:error result)))
      (is (not (contains? result :data)))
      (is (= :not-requested (:schema-validation result)))
      (is (= "gemini-3-flash-preview" (get-in result [:native :model])))
      (is (= 120 (get-in result [:native :usage "total_tokens"])))
      (is (= "success" (get-in result [:native :terminal "status"])))
      (testing "the prompt goes to stdin, never argv"
        (is (= {"argv" ["--output-format" "stream-json" "--model" "gemini-3-flash-preview"]
                "stdin" "--leading-flag\nUnicode: λ café 🦀"}
               (select-keys (seen cwd) ["argv" "stdin"]))))
      (testing "retained events are its messages, not init or result"
        (is (= ["message" "message" "message"] (mapv #(get % "type") (get-in result [:native :events])))))
      (testing "the event log holds the common events"
        (is (= [[:run-state {:state :running :session-id "7d1f0c52-4a51-4a0e-9d57-0d4b8f6a2c11"}]
                [:unknown {:native-type "message"}]
                [:message {:text "FO"}]
                [:message {:text "UR"}]
                [:run-state {:state :completed}]]
               (let [handle (core/start! (request cwd) {:binary binary})]
                 @handle
                 (mapv (juxt :type :data) (:events (core/events handle 0))))
               (mapv (juxt :type :data) @events)))))))

(deftest the-final-text-is-what-follows-the-last-tool-call
  (with-fixture [cwd {"mode" "tools" "chunks" ["al" "pha"]}]
    (let [handle (core/start! (request cwd) {:binary binary})
          result @handle]
      (is (= :completed (:status result)))
      (is (= "alpha" (:text result)))
      (is (= [[:tool {:name "read_file" :id "read_file__call_1" :native-type "tool_use"}]
              [:tool {:id "read_file__call_1" :native-type "tool_result" :status "success"}]]
             (->> (:events (core/events handle)) (filter #(= :tool (:type %))) (mapv (juxt :type :data)))))))
  (testing "a turn that ends on a tool call keeps the text before it"
    (with-fixture [cwd {"mode" "tools" "chunks" []}]
      (is (= "I will read the file." (:text (run cwd)))))))

(deftest a-conversation-resumes-the-reported-session
  (with-fixture [cwd {}]
    (let [chat (core/conversation (dissoc (request cwd) :prompt) {:binary binary})
          first-turn @(core/turn! chat "Pick a number.")
          second-turn @(core/turn! chat "Double it.")]
      (is (= :completed (:status first-turn) (:status second-turn)))
      (is (= (:session first-turn) (:session second-turn)))
      (is (= ["--output-format" "stream-json" "--resume" (get-in first-turn [:session :id])]
             (get (seen cwd) "argv")))))
  (testing "a resumed turn that reports another session fails"
    (with-fixture [cwd {"session" "11111111-2222-3333-4444-555555555555"}]
      (let [result (run cwd {:session {:provider :gemini :id session-id}})]
        (is (= :failed (:status result)))
        (is (= {:kind :protocol :reason :session-mismatch} (select-keys (:error result) [:kind :reason])))
        (is (= session-id (get-in result [:native :session-error :expected-session-id])))))))

(deftest failures-say-what-happened
  (testing "an error result is a provider failure with the CLI's message and exit code"
    (with-fixture [cwd {"mode" "error"}]
      (let [result (run cwd)]
        (is (= :failed (:status result)))
        (is (= {:kind :provider :message "[API Error: synthetic model failure]" :provider-exit-code 1}
               (:error result)))
        (is (= "Error when talking to Gemini API\n" (get-in result [:native :stderr]))))))
  (testing "a CLI that is not signed in fails at once, with a reason"
    (with-fixture [cwd {"mode" "signed-out"}]
      (let [result (run cwd)]
        (is (= :failed (:status result)))
        (is (= {:kind :provider :reason :not-signed-in :provider-exit-code 41}
               (dissoc (:error result) :message)))
        (is (re-find #"GEMINI_API_KEY" (get-in result [:native :stderr]))))))
  (testing "an untrusted working directory fails with a reason that names :skip-trust"
    (with-fixture [cwd {"mode" "untrusted"}]
      (let [error (:error (run cwd))]
        (is (= {:kind :provider :reason :untrusted-directory :provider-exit-code 55} (dissoc error :message)))
        (is (re-find #":skip-trust" (:message error))))))
  (testing "another exit without events is a plain provider failure"
    (with-fixture [cwd {"mode" "no-result" "exit" 3}]
      (is (= {:kind :provider :message "Provider exited unsuccessfully" :provider-exit-code 3}
             (:error (run cwd))))))
  (testing "a stream that ends without a result, or with no text, is a protocol failure"
    (with-fixture [cwd {"mode" "no-result"}]
      (is (= {:kind :protocol :message "Missing native terminal event" :provider-exit-code 0}
             (:error (run cwd)))))
    (with-fixture [cwd {"mode" "no-text"}]
      (is (= :protocol (get-in (run cwd) [:error :kind]))))
    (with-fixture [cwd {"status" "partial"}]
      (is (= "Gemini result is missing a valid status" (get-in (run cwd) [:error :message])))))
  (testing "invalid token counts are a protocol failure"
    (with-fixture [cwd {"stats" {"input_tokens" -1}}]
      (is (= {:kind :protocol :message "Native terminal token counts are invalid" :provider-exit-code 0}
             (:error (run cwd)))))))

(deftest a-running-turn-is-cancellable
  (with-fixture [cwd {"mode" "gated"}]
    (let [handle (core/start! (request cwd) {:binary binary :interrupt-grace-ms 100})]
      (try
        (wait-ready! cwd)
        (is (= "working" (get-in (core/snapshot handle) [:progress :text-preview])))
        (is (true? (core/cancel! handle)))
        (let [result (deref handle 5000 ::stuck)]
          (is (= :cancelled (:status result)))
          (is (= "working" (:text result))))
        (finally (core/cancel! handle))))))
