(ns clajent.session-structured-result-test
  (:require [clojure.test :refer :all]
            [clojure.java.io :as io]
            [clojure.data.json :as encoding]
            [clajent.internal.session :as session]
            [clajent.internal.session-data :as data]
            [clajent.internal.strict-json :as json]
            [clajent.internal.claude-duplex :as claude]
            [clajent.internal.codex-connection :as codex]
            [clajent.session-test :as opening]
            [clajent.session-data-test :as facts]
            [clajent.session-result-test :as guards]
            [clajent.session-turn-test :as turns]
            [clajent.process-test :as fixture]))

(defmacro with-session [[h conn cwd provider settings schema?] & body]
  `(fixture/with-fixture [~cwd ~settings]
     (let [provider# ~provider captured# (atom nil)
           native-open# (case provider# :claude claude/open! :codex codex/open!)
           req# (cond-> (opening/opening provider# ~cwd)
                  (and (= provider# :claude) ~schema?) (assoc-in [:provider-options :json-schema] false))
           capture# (fn [opts#] (let [c# (native-open# opts#)] (reset! captured# c#) c#))
           _# (.setExecutable (io/file (:binary req#)) true)
           opened# (with-redefs [claude/open! (if (= provider# :claude) capture# claude/open!)
                                codex/open! (if (= provider# :codex) capture# codex/open!)]
                     (session/open! req# 5000))
           ~h (:handle opened#) ~conn @captured#]
       (try (is (= :opened (:status opened#))) (fixture/wait-ready! ~cwd)
            (loop [n# 0]
              (when (seq (:pending-writes @(:state ~conn)))
                (when (> n# 400) (throw (ex-info "Fixture write admission unsettled" {})))
                (Thread/sleep 5) (recur (inc n#))))
            ~@body
            (finally (when ~h (session/close! ~h)))))))
(defn request [provider schema?]
  (cond-> {:prompt "explicit literal turn"}
    (and (= provider :codex) schema?) (assoc :provider-options {:output-schema false})))
(defn format-for [provider] (case provider :claude :native-structured-output :codex :json-document))
(defn error [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))
(def identity {:observed {:status :unknown} :native-turn-id {:status :unknown} :local-turn-index nil})
(def settled {:provider :codex :transport :codex-app-server :format :json-document :status :settled
              :root {:status :completed :identity identity :partial-text "" :error nil}
              :output {:status :decoded :data nil}})
(def cases
  [[settled true]
   [(assoc-in settled [:root :status] :failed) false] [(assoc-in settled [:output :data] false) true]
   [(assoc-in settled [:output :data] [nil {"value" "λ"}]) true]
   [(assoc settled :output {:status :error :reason :invalid-json-document}) true]
   [(-> settled (assoc-in [:root :status] :failed)
        (assoc :output {:status :not-evaluated :reason :root-not-completed})) true]
   [{:provider :claude :transport :claude-duplex :format :native-structured-output
     :status :pending :wait-status :expired} true]
   [(assoc-in settled [:output :data] (Object.)) false]
   [(assoc settled :status :completed) false]
   [(assoc settled :native {:resource (Object.)}) false]
   [(update settled :output dissoc :data) false]
   [(assoc-in settled [:root :identity :local-turn-index] -1) false]])

(deftest structured-shapes-preserve-data-presence-and-bounded-errors
  (doseq [[value valid?] cases]
    (is (= valid? (nil? ((data/checker data/structured-turn-result) value)))))
  (is (= {:path [:output :data] :reason :missing-value}
         (-> ((data/checker data/structured-turn-result) (update settled :output dissoc :data)) :problems first)))
  (is (= false (get-in (data/validate! data/structured-turn-result (assoc-in settled [:output :data] false)) [:output :data]))))

(deftest original-owned-root-and-values-survive-reuse-close-and-local-decoding
  (doseq [provider [:claude :codex]]
    (let [values [nil false true 7 1.25M "" " {\"looks\":1} " [] {} [nil false {"λ" "\n\u0000"}]]
          cases (mapv #(case provider :claude {"omit_result" true "structured_output" %}
                                      :codex {"text" (encoding/write-str %)}) values)]
      (with-session [h conn cwd provider {"managed" true "turn_cases" cases} true]
        (let [saved (atom [])]
          (doseq [[index expected] (map-indexed vector values)]
            (let [turn (session/start-turn! h (request provider true))
                  raw (deref (get-in (session/turn-signals turn) [:native :result]) 2000 ::stuck)
                  report (guards/no-new-effects (session/await-structured-turn turn (format-for provider) 1))]
              (swap! saved conj [turn report])
              (is (= :settled (:status report)))
              (is (= :completed (get-in report [:root :status])))
              (is (= :decoded (get-in report [:output :status])))
              (is (= expected (get-in report [:output :data])))
              (is (contains? (:output report) :data))
              (is (= (:connection-id @(:state conn)) (get-in report [:root :identity :observed :connection-id])))
              (is (= (if (= provider :claude) index nil) (get-in report [:root :identity :local-turn-index])))
              (when (= provider :claude) (is (identical? (:data raw) (get-in report [:output :data]))))
              (is (= :completed (:status raw)))
              (is (= (inc index) (count (turns/inputs provider cwd))))))
          (session/close! h)
          (doseq [[turn expected] @saved]
            (is (= expected (guards/no-new-effects (session/await-structured-turn turn (format-for provider) 1)))))
          (is (false? (fixture/fixture-alive? cwd))))))))

(deftest local-json-errors-are-not-native-root-failure-or-retries
  (doseq [text ["{} {}" "false null" "{invalid}" "\u0000" "" "text outside JSON"]]
    (with-session [h conn cwd :codex {"managed" true "turn_cases" [{"text" text}]} true]
      (let [turn (session/start-turn! h (request :codex true))
            raw (deref (get-in (session/turn-signals turn) [:native :result]) 2000 ::stuck)
            report (guards/no-new-effects (session/await-structured-turn turn :json-document 1))]
        (is (= :completed (:status raw) (get-in report [:root :status])))
        (is (= {:status :error :reason :invalid-json-document} (:output report)))
        (is (= text (:answer (session/await-turn turn 1))))
        (is (= 1 (count (turns/inputs :codex cwd))))
        (is (nil? (get-in report [:root :error])))
        (is (not (contains? (:output report) :data)))))))

(deftest pending-and-noncompleted-roots-never-decode-receipts-or-partial-text
  (doseq [provider [:claude :codex]]
    (with-session [h conn cwd provider {"managed" true "turn_cases"
                                       [(case provider :claude {"mode" "gated" "structured_output" false}
                                                       :codex {"mode" "gated" "text" "false"})]} true]
      (let [turn (session/start-turn! h (request provider true))]
        (fixture/wait-file! cwd "turn-ready")
        (is (= {:provider provider :transport (case provider :claude :claude-duplex :codex :codex-app-server)
                :format (format-for provider) :status :pending :wait-status :expired}
               (guards/no-new-effects (session/await-structured-turn turn (format-for provider) 1))))
        (is (= 1 (count (turns/inputs provider cwd))))
        (spit (io/file cwd "turn-release") "")
        (is (= :decoded (get-in (session/await-structured-turn turn (format-for provider) 2000) [:output :status]))))))
  (doseq [[provider case expected]
          [[:claude {"is_error" true "subtype" "error_during_execution" "structured_output" false} :failed]
           [:codex {"status" "failed" "text" "{invalid}"} :failed]
           [:codex {"status" "interrupted" "text" "{invalid}"} :interrupted]
           [:claude {"mode" "eof"} :closed]]]
    (with-session [h conn cwd provider {"managed" true "turn_cases" [case]} true]
      (let [turn (session/start-turn! h (request provider true))
            _ (deref (get-in (session/turn-signals turn) [:native :result]) 2000 ::stuck)
            report (guards/no-new-effects
                     (with-redefs [json/read-document (fn [& _] (throw (AssertionError. "No decode")))]
                       (session/await-structured-turn turn (format-for provider) 1)))]
        (is (= expected (get-in report [:root :status])))
        (is (= {:status :not-evaluated :reason :root-not-completed} (:output report)))
        (is (= 1 (count (turns/inputs provider cwd))))))))

(deftest explicit-schema-and-format-errors-precede-waiting-without-effects
  (is (= {:kind :invalid-input :path [:turn] :reason :invalid-value}
         (error #(session/await-structured-turn nil :json-document 1))))
  (doseq [provider [:claude :codex]]
    (with-session [h conn cwd provider {"managed" true "turn_cases" [{"mode" "gated"}]} false]
      (let [turn (session/start-turn! h (request provider false))]
        (fixture/wait-file! cwd "turn-ready")
        (doseq [format [nil "json" :future (Object.) (if (= provider :claude) :json-document :native-structured-output)]]
          (is (= {:kind :invalid-input :path [:format] :reason :unsupported-format}
                 (guards/no-new-effects (error #(session/await-structured-turn turn format 1))))))
        (doseq [wait [nil false 0 -1 1.5 (inc (bigint Integer/MAX_VALUE))]]
          (is (= {:kind :invalid-input :path [:timeout-ms] :reason :invalid-value}
                 (error #(session/await-structured-turn turn (format-for provider) wait)))))
        (is (= {:kind :unsupported-configuration :stage :structured-result :reason :schema-not-requested}
               (guards/no-new-effects (error #(session/await-structured-turn turn (format-for provider) 1)))))
        (is (= 1 (count (turns/inputs provider cwd))))
        (spit (io/file cwd "turn-release") "")
        (is (= :completed (:status (session/await-turn turn 2000))))))))


(deftest wider-native-json-overrides-do-not-authorize-structured-decoding
  (doseq [schema [nil "raw-extension" [] 7]]
    (with-session [h conn cwd :codex {"managed" true "turn_cases" [{"text" "{}"}]} false]
      (let [turn (session/start-turn! h {:prompt "raw native override" :provider-options {:output-schema schema}})
            raw (deref (get-in (session/turn-signals turn) [:native :result]) 2000 ::stuck)]
        (is (= :completed (:status raw)))
        (is (= schema (get-in raw [:start-params "outputSchema"])))
        (is (= {:kind :unsupported-configuration :stage :structured-result :reason :schema-not-requested}
               (guards/no-new-effects (error #(session/await-structured-turn turn :json-document 1)))))
        (is (= "{}" (:answer (session/await-turn turn 1))))))))
