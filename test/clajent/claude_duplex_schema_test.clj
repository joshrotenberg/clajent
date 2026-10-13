(ns clajent.claude-duplex-schema-test
  (:require [clojure.test :refer :all]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clajent.internal.claude-duplex :as duplex]
            [clajent.internal.owned-stdio :as stdio]
            [clajent.internal.structured-request :as structured]
            [clajent.session :as session]
            [clajent.session-test :as openings]
            [clajent.turn-request-test :as support]
            [clajent.session-work-test :as guards]
            [clajent.process-test :as fixture]))

(defrecord Schema [type])
(def values [false true {} {"type" "object" "x-extension" [nil false "λ\n\u0000$(literal)"]}])

(deftest spawn-schema-preserves-omission-booleans-and-exact-json-argument
  (is (= ["--print" "--verbose" "--output-format" "stream-json" "--input-format" "stream-json"]
         (duplex/argv {})))
  (doseq [schema values]
    (let [argv (guards/no-managed-effects (duplex/argv {:json-schema schema}))
          encoded (last argv)]
      (is (= "--json-schema" (nth argv 6)))
      (is (= 8 (count argv)))
      (is (= (json/write-str schema) encoded))
      (is (= schema (json/read-str encoded)))
      (is (not (.contains encoded "\u0000")))))
  (is (= ["--json-schema" "false" "--permission-prompt-tool" "stdio"]
         (take-last 4 (duplex/argv {:json-schema false :model "haiku" :tools []
                                  :permission-mode "dontAsk" :permission-prompts? true})))))

(deftest invalid-schema-and-encoding-errors-precede-native-launch
  (let [opens (atom 0)]
    (with-redefs [stdio/open! (fn [& _] (swap! opens inc) (throw (AssertionError. "No launch")))]
      (doseq [value [nil "{}" "schema.json" [] 7 {:type "object"} (->Schema "object")
                     {"bad" (Object.)} {"bad" ##NaN} {"bad" 1/2}]]
        (let [native (support/error #(duplex/open! {:binary "unused" :cwd "/tmp" :json-schema value}))
              opening {:provider :claude :cwd "/tmp" :provider-options {:json-schema value}}
              shared (support/error #(session/open! opening 5000))]
          (is (= {:kind :invalid-input :path [:json-schema] :reason :invalid-value} native))
          (is (= {:kind :invalid-input :path [:provider-options :json-schema] :reason :invalid-value} shared))))
      (let [failure (Exception. "synthetic encoding failure")]
        (with-redefs [json/write-str (fn [& _] (throw failure))]
          (is (identical? failure (try (duplex/open! {:json-schema false}) nil
                                     (catch Exception e e)))))))
    (is (zero? @opens))))

(deftest schema-intent-composes-with-common-opening-and-stopped-owned-child
  (doseq [schema values]
    (fixture/with-fixture [cwd {}]
      (let [intent {:provider :claude :output-schema schema}
            stage (guards/no-managed-effects (structured/plan intent))
            req (update (openings/opening :claude cwd) :provider-options merge (:provider-options stage))
            p (guards/no-managed-effects (session/plan req))
            _ (.setExecutable (io/file (:binary req)) true)
            opened (session/open! req 5000) h (:handle opened)]
        (try
          (is (= :planned (:status stage)))
          (is (= :opening (:stage stage)))
          (is (identical? schema (get-in stage [:provider-options :json-schema])))
          (is (identical? req (:request p)))
          (is (= :opened (:status opened)))
          (fixture/wait-ready! cwd)
          (is (= (get-in p [:process :argv]) (json/read-str (slurp (io/file cwd "argv.json")))))
          (is (= :unknown (get-in (session/snapshot h) [:identity :observed :status])))
          (is (not (.exists (io/file cwd "seen.jsonl"))))
          (is (= :unsupported-provider-option
                 (:reason (support/error #(session/turn-plan h {:prompt "literal" :provider-options {:json-schema schema}})))))
          (is (not (.exists (io/file cwd "seen.jsonl"))))
          (let [closed (session/close! h)]
            (is (= :closed (:status closed)))
            (is (false? (get-in closed [:connection :alive?])))
            (is (false? (fixture/fixture-alive? cwd))))
          (finally (when h (session/close! h))))))))
