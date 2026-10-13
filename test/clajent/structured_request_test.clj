(ns clajent.structured-request-test
  (:require [clojure.test :refer :all]
            [clajent.internal.structured-request :as structured]
            [clajent.internal.data :as data]
            [clajent.internal.request :as one-shot]
            [clajent.internal.codex-turn :as codex]
            [clajent.internal.claude-duplex :as claude]
            [clajent.session-work-test :as no-effects]
            [clajent.turn-request-test :as support]
            [clojure.data.json :as json]))

(defrecord Intent [provider output-schema])
(def cases
  [[{:provider :codex :output-schema false} true]
   [{:provider :claude :output-schema true} true]
   [{:provider :codex :output-schema {}} true]
   [{:provider :claude :output-schema {"type" "object" "x-future" [nil false "λ\u0000"]}} true]
   [nil false] [{} false] [(->Intent :codex false) false]
   [{:output-schema {}} false] [{:provider :codex} false]
   [{:provider "codex" :output-schema {}} false]
   [{:provider :codex :output-schema nil} false]
   [{:provider :codex :output-schema []} false]
   [{:provider :codex :output-schema {:type "object"}} false]
   [{:provider :claude :output-schema {} :prompt "owned elsewhere"} false]
   [{:provider :codex :output-schema {} :thread-id "caller"} false]])

(deftest supported-schema-root-shared-with-legacy-request-without-changing-native-domain
  (doseq [value [false true {} {"type" "object" "x-native" [nil false "literal"]}
                 nil "object" [] 7 {:type "object"} (->Intent :codex false)
                 {"bad" (Object.)} {"bad" ##NaN} {"bad" 1/2}]]
    (let [valid? (data/json-schema? value)
          error (support/error #(one-shot/validate-data {:provider :codex :cwd "/tmp" :prompt "literal"
                                                        :output-schema value} {}))]
      (is (= valid? (nil? error)))
      (when error (is (= {:kind :invalid-input :path [:output-schema]} error)))))
  ;; Native raw JSON override has a wider domain, including null/scalars/arrays.
  (doseq [value [nil "raw" [] 7 false]]
    (is (= value (get (codex/params "c5bcce9c-3562-4d6f-b665-447d9b410333" "literal"
                                   {:output-schema value}) "outputSchema")))))

(deftest schema-intent-errors-are-closed-bounded-and-checker-compatible
  (doseq [[intent valid?] cases]
    (is (= valid? (nil? (structured/check intent))))
    (is (= valid? (nil? (support/error #(structured/validate! intent))))))
  (doseq [intent [{(Object.) (Object.)} {:provider :codex :output-schema {"bad" (Object.)}}
                  {(apply str (repeat 2000 "private")) (Object.)}]]
    (let [error (support/error #(structured/plan intent)) problems (structured/check intent)]
      (is (= :invalid-input (:kind error)))
      (is (< (count (pr-str error)) 150))
      (is (< (count (pr-str problems)) 150))
      (is (not (contains? problems :value)))))
  (is (= {:kind :invalid-input :path [:output-schema] :reason :missing-value}
         (support/error #(structured/plan {:provider :codex})))))

(deftest pure-provider-staging-preserves-schema-and-never-encodes-or-sends
  (doseq [provider [:claude :codex] value [false true {} {"type" "object" "x-extension" [nil "λ\u0000"]}]]
    (let [intent {:provider provider :output-schema value}
          p (no-effects/no-managed-effects
              (with-redefs [json/write-str (fn [& _] (throw (AssertionError. "No encoding")))]
                (structured/plan intent)))]
      (is (identical? intent (:request p)))
      (is (= provider (:provider p)))
      (is (not (contains? p :connection-id)))
      (is (not (contains? p :ready?)))
      (is (not (contains? p :prompt)))
      (if (= provider :codex)
        (do (is (= :planned (:status p)))
            (is (= :turn-start (:stage p)))
            (is (identical? value (get-in p [:provider-options :output-schema]))))
        (do (is (= :unsupported (:status p)))
            (is (= :opening (:stage p)))
            (is (= :managed-schema-opening-unsupported (:reason p)))
            (is (not (contains? p :provider-options))))))))

(deftest unsupported-claude-plan-reflects-current-duplex-boundary-not-provider-inability
  (is (= :invalid-input (:kind (support/error #(claude/argv {:json-schema {"type" "object"}})))))
  (is (= :unsupported (:status (structured/plan {:provider :claude :output-schema {}}))))
  ;; One-shot mapping is still supported and owns JSON encoding, not this intent plan.
  (is (some #{"--json-schema"}
            (:argv (one-shot/plan {:provider :claude :cwd "/tmp" :prompt "literal" :output-schema false} {})))))
