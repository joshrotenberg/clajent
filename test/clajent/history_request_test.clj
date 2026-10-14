(ns clajent.history-request-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clajent.internal.history-request :as history]
            [clajent.internal.process :as process]
            [clajent.internal.owned-stdio :as stdio]
            [clajent.internal.codex-connection :as rpc]))

(def request {:provider :claude :mode :filename-and-stat :files [] :limits {:max-files 32}})
(defrecord History [provider mode files limits])
(defrecord Limits [max-files])
(defn error [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))
(defmacro no-effects [& body]
  `(with-redefs [slurp (fn [& _#] (throw (AssertionError. "No content read")))
                 spit (fn [& _#] (throw (AssertionError. "No writes")))
                 io/file (fn [& _#] (throw (AssertionError. "No filesystem helper")))
                 io/input-stream (fn [& _#] (throw (AssertionError. "No stream read")))
                 process/start! (fn [& _#] (throw (AssertionError. "No runner")))
                 process/daemon! (fn [& _#] (throw (AssertionError. "No worker")))
                 stdio/open! (fn [& _#] (throw (AssertionError. "No connection")))
                 rpc/request! (fn [& _#] (throw (AssertionError. "No RPC")))] ~@body))

(def cases
  [[request true]
   [(assoc request :provider :codex :files ["/missing/rollout-text-ABCDEF01-1234-5678-90AB-CDEF01234567.jsonl"]) true]
   [(assoc request :files ["/a.jsonl" "/a.jsonl"]) true]
   [nil false] [(->History :claude :filename-and-stat [] {:max-files 32}) false]
   [(dissoc request :provider) false] [(assoc request :provider "claude") false]
   [(assoc request :mode :transcript) false] [(dissoc request :mode) false]
   [(dissoc request :limits) false] [(assoc request :limits nil) false]
   [(assoc request :limits {}) false] [(assoc request :limits (->Limits 32)) false]
   [(assoc-in request [:limits :max-files] false) false]
   [(assoc-in request [:limits :max-files] 0) false]
   [(assoc-in request [:limits :max-files] 1025) false]
   [(assoc-in request [:limits :max-files] 32.0) false]
   [(assoc request :limits {:max-files 32 :extra false}) false]
   [(dissoc request :files) false] [(assoc request :files nil) false]
   [(assoc request :files '("/x.jsonl")) false]
   [(assoc request :files ["relative.jsonl"]) false]
   [(assoc request :files ["/a\u0000b.jsonl"]) false]
   [(assoc request :files ["/ok.jsonl" (Object.)]) false]
   [(assoc request :files (vec (repeat 33 "/x.jsonl"))) false]
   [(assoc request :handle (Object.)) false]])

(deftest bounded-closed-request-and-nil-pass-checker
  (doseq [[value expected] cases]
    (no-effects
      (is (= expected (nil? (history/check value))))
      (if expected
        (is (identical? value (history/validate! value)))
        (let [e (error #(history/plan value))]
          (is (= :invalid-input (:kind e)))
          (is (< (count (pr-str e)) 140))))))
  (is (= {:kind :invalid-input :path [:files 1] :reason :invalid-value}
         (error #(history/plan (assoc request :files ["/ok.jsonl" "relative"])))))
  (let [secret (apply str (repeat 10000 "private"))]
    (is (= {:kind :invalid-input :path [] :reason :unsupported-option}
           (error #(history/plan (assoc request secret secret)))))
    (is (= {:kind :invalid-input :path [:files 0] :reason :invalid-value}
           (error #(history/plan (assoc request :files [(str "/" secret)])))))))

(deftest pure-plan-preserves-input-and-never-observes-file-state
  (doseq [provider [:claude :codex]]
    (let [files ["/does-not-exist/../literal λ/Not-UUID.jsonl" "/does-not-exist/../literal λ/Not-UUID.jsonl"]
          r (assoc request :provider provider :files files)
          p (no-effects (history/plan r))]
      (is (identical? r (:request p)))
      (is (= files (mapv #(get-in % [:source :path]) (:entries p))))
      (is (= 2 (count (:entries p))))
      (is (= [:not-inspected :not-inspected] (mapv :availability (:entries p))))
      (is (= {:scope :supplied-files :files-requested 2 :files-inspected 0} (:coverage p)))
      (is (= :not-performed (:io p)))
      (is (not (contains? p :handle)))
      (is (not-any? #(contains? % :file) (:entries p)))
      (is (= p (edn/read-string (pr-str p))))
      (is (= (if (= provider :claude)
               {:status :candidate :id "Not-UUID" :basis :supplied-filename}
               {:status :unknown :reason :unrecognized-filename})
             (get-in p [:entries 0 :identity]))))))

(deftest native-filename-subsets-preserve-case-and-withhold-large-candidates
  (doseq [[provider path expected]
          [[:claude "/x/ exact λ .jsonl" {:status :candidate :id " exact λ " :basis :supplied-filename}]
           [:claude "/x/.jsonl" {:status :unknown :reason :unrecognized-filename}]
           [:claude "/x/name.jsonl/" {:status :unknown :reason :unrecognized-filename}]
           [:claude "/" {:status :unknown :reason :unrecognized-filename}]
           [:codex "/x/rollout-text-ABCDEF01-1234-5678-90AB-CDEF01234567.jsonl"
            {:status :candidate :id "ABCDEF01-1234-5678-90AB-CDEF01234567" :basis :supplied-filename}]
           [:codex "/x/rollout-ABCDEF01-1234-5678-90AB-CDEF01234567.jsonl"
            {:status :unknown :reason :unrecognized-filename}]
           [:codex "/x/rollout-text-a-b-c-d-e.jsonl" {:status :unknown :reason :unrecognized-filename}]
           [:codex "/x/rollout-text-abcdef01-1234-5678-90ab-cdef01234567.jsonl/"
            {:status :unknown :reason :unrecognized-filename}]]]
    (is (= expected (get-in (no-effects (history/plan (assoc request :provider provider :files [path])))
                           [:entries 0 :identity]))))
  (let [id (apply str (repeat 1025 "λ")) path (str "/x/" id ".jsonl")
        p (history/plan (assoc request :files [path]))]
    (is (= {:status :withheld :reason :identity-too-large :length 1025} (get-in p [:entries 0 :identity])))
    (is (= path (get-in p [:entries 0 :source :path])))))

(deftest exact-explicit-budgets-empty-input-and-index-bounds
  (doseq [budget [1 32 1024 1024N]]
    (let [r (assoc-in request [:limits :max-files] budget)]
      (is (identical? r (:request (no-effects (history/plan r)))))))
  (is (= [] (:entries (history/plan request))))
  (let [r (assoc request :files (vec (repeat 1024 "/x.jsonl")) :limits {:max-files 1024})]
    (is (= 1024 (count (:entries (history/plan r)))))
    (is (= {:kind :invalid-input :path [:files] :reason :budget-exceeded}
           (error #(history/plan (assoc-in r [:limits :max-files] 1023))))))
  (is (= {:kind :invalid-input :path [:files] :reason :invalid-value}
         (error #(history/plan (assoc request :files (vec (repeat 1025 "/x.jsonl")))))))
  (let [path (str "/" (apply str (repeat 4095 "x")))]
    (is (nil? (history/check (assoc request :files [path]))))
    (is (= [:files 0] (:path (error #(history/plan (assoc request :files [(str path "x")]))))))))
