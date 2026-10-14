(ns clajent.history-data-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.edn :as edn]
            [clajent.internal.history-data :as history]
            [clajent.history-request-test :as request-fixtures]))

(def intent {:provider :claude :mode :filename-and-stat :files ["/fixture/ exact λ .jsonl"]
             :limits {:max-files 32}})
(def zero-stats {:status :inspected :size-bytes 0 :modified-ms 0})
(def valid-report (history/report intent [zero-stats]))
(defrecord Report [status provider mode evidence entries coverage])
(defrecord Stats [status size-bytes modified-ms])
(def cases
  [[valid-report true]
   [(history/report (assoc intent :files []) []) true]
   [(history/report intent [{:status :inspected :size-bytes Long/MAX_VALUE :modified-ms Long/MIN_VALUE}]) true]
   [(history/report intent [{:status :failed :reason :missing}]) true]
   [(history/report intent [{:status :failed :reason :interrupted}]) true]
   [(history/report intent [{:status :failed :reason :invalid-path}]) true]
   [(history/report intent [{:status :not-inspected :reason :not-attempted}]) true]
   [nil false] [{} false] [(map->Report valid-report) false]
   [(assoc valid-report :provider :unknown) false]
   [(assoc valid-report :evidence :filesystem-observed) false]
   [(assoc valid-report :mode :transcript) false]
   [(assoc valid-report :status :completed) false]
   [(assoc valid-report :entries nil) false]
   [(assoc valid-report :entries (vec (repeat 1025 (first (:entries valid-report))))) false]
   [(assoc valid-report :entries (list (first (:entries valid-report)))) false]
   [(assoc valid-report :raw (Object.)) false]
   [(assoc-in valid-report [:entries 0 :source :path] "relative") false]
   [(assoc-in valid-report [:entries 0 :source :kind] :codex-rollout-jsonl) false]
   [(assoc-in valid-report [:entries 0 :identity :status] :observed) false]
   [(assoc-in valid-report [:entries 0 :identity :id] "requested-not-filename") false]
   [(assoc-in valid-report [:entries 0 :identity :raw] (Object.)) false]
   [(assoc-in valid-report [:entries 0 :file] (->Stats :inspected 0 0)) false]
   [(assoc-in valid-report [:entries 0 :file :size-bytes] -1) false]
   [(assoc-in valid-report [:entries 0 :file :size-bytes] false) false]
   [(assoc-in valid-report [:entries 0 :file :size-bytes] 0.0) false]
   [(assoc-in valid-report [:entries 0 :file :modified-ms] nil) false]
   [(assoc-in valid-report [:entries 0 :file :modified-ms] (inc (bigint Long/MAX_VALUE))) false]
   [(assoc-in valid-report [:entries 0 :file :modified-ms] (dec (bigint Long/MIN_VALUE))) false]
   [(assoc-in valid-report [:entries 0 :file :raw] "private") false]
   [(assoc-in valid-report [:entries 0 :file] {:status :failed :reason :missing :size-bytes 0}) false]
   [(assoc-in valid-report [:entries 0 :file] {:status :failed :reason "private exception"}) false]
   [(assoc-in valid-report [:entries 0 :file] {:status :not-inspected :reason :missing}) false]
   [(assoc-in valid-report [:coverage :files-attempted] 0) false]
   [(assoc-in valid-report [:coverage :files-requested] nil) false]
   [(assoc-in valid-report [:coverage :files-inspected] 1025) false]
   [(assoc-in valid-report [:coverage :complete?] nil) false]
   [(assoc-in valid-report [:coverage :scope] :all-history) false]
   [(assoc-in valid-report [:coverage :secret] "private") false]])

(deftest exact-supplied-metadata-and-filename-candidates-no-effects
  (doseq [provider [:claude :codex]]
    (let [path (if (= provider :claude) "/fixture/ exact λ .jsonl"
                   "/fixture/rollout-text-ABCDEF01-1234-5678-90AB-CDEF01234567.jsonl")
          paths [path path "/fixture/unrecognized"]
          r (assoc intent :provider provider :files paths)
          outcomes [zero-stats {:status :inspected :size-bytes 3N :modified-ms -17N}
                    {:status :failed :reason :missing}]
          report (request-fixtures/no-effects (history/report r outcomes))]
      (is (= paths (mapv #(get-in % [:source :path]) (:entries report))))
      (is (every? true? (map identical? outcomes (map :file (:entries report)))))
      (is (= :candidate (get-in report [:entries 0 :identity :status])))
      (is (= :unknown (get-in report [:entries 2 :identity :status])))
      (is (= :supplied-outcomes (:evidence report)))
      (is (= {:scope :supplied-files :files-requested 3 :files-attempted 3
              :files-inspected 2 :attempts-complete? true :complete? false} (:coverage report)))
      (is (nil? (request-fixtures/no-effects (history/check report))))
      (is (identical? report (history/validate! report)))
      (is (= report (edn/read-string (pr-str report))))
      (is (not (contains? report :request)))
      (is (not (contains? report :handle))))))

(deftest explicit-failure-versus-unattempted-versus-empty-coverage
  (doseq [reason history/failure-reasons]
    (let [r (history/report intent [{:status :failed :reason reason}])]
      (is (= reason (get-in r [:entries 0 :file :reason])))
      (is (= 1 (get-in r [:coverage :files-attempted])))
      (is (= 0 (get-in r [:coverage :files-inspected])))
      (is (true? (get-in r [:coverage :attempts-complete?])))
      (is (false? (get-in r [:coverage :complete?])))))
  (let [r (history/report intent [{:status :not-inspected :reason :not-attempted}])]
    (is (= 1 (count (:entries r))))
    (is (= 0 (get-in r [:coverage :files-attempted])))
    (is (false? (get-in r [:coverage :attempts-complete?])))
    (is (false? (get-in r [:coverage :complete?]))))
  (is (= {:scope :supplied-files :files-requested 0 :files-attempted 0 :files-inspected 0
          :attempts-complete? true :complete? true}
         (:coverage (history/report (assoc intent :files []) []))))
  (is (true? (get-in valid-report [:coverage :complete?])))
  (let [path (str "/fixture/" (apply str (repeat 1025 "λ")) ".jsonl")
        r (history/report (assoc intent :files [path]) [zero-stats])]
    (is (= {:status :withheld :reason :identity-too-large :length 1025}
           (get-in r [:entries 0 :identity])))
    (is (= path (get-in r [:entries 0 :source :path])))
    (is (nil? (history/check r))))
  (let [r (history/report (assoc intent :files (vec (repeat 1024 "/fixture/x.jsonl"))
                               :limits {:max-files 1024}) (vec (repeat 1024 zero-stats)))]
    (is (= 1024 (get-in r [:coverage :files-inspected])))
    (is (nil? (history/check r)))))

(deftest closed-report-checker-and-cross-field-consistency
  (doseq [[value expected] cases]
    (is (= expected (nil? (request-fixtures/no-effects (history/check value)))))
    (if expected
      (is (identical? value (history/validate! value)))
      (let [e (request-fixtures/error #(history/validate! value))]
        (is (= :contract (:kind e)))
        (is (< (count (pr-str e)) 170)))))
  (doseq [[path reason]
          [[[:provider] :invalid-value]
           [[:entries 0 :source] :inconsistent-source]
           [[:entries 0 :identity] :inconsistent-identity]
           [[:coverage] :inconsistent-coverage]]]
    (let [value (case reason
                  :invalid-value (assoc valid-report :provider :bad)
                  :inconsistent-source (assoc-in valid-report [:entries 0 :source :kind] :codex-rollout-jsonl)
                  :inconsistent-identity (assoc-in valid-report [:entries 0 :identity :status] :observed)
                  :inconsistent-coverage (assoc-in valid-report [:coverage :files-inspected] 0))]
      (is (= {:kind :contract :path path :reason reason}
             (request-fixtures/error #(history/validate! value)))))))

(deftest malformed-outcomes-and-requests-reject-with-bounded-indexed-errors
  (doseq [outcomes [nil [] [zero-stats zero-stats] (list zero-stats)]]
    (is (= {:kind :invalid-input :path [:outcomes] :reason :count-mismatch}
           (request-fixtures/error #(request-fixtures/no-effects (history/report intent outcomes))))))
  (doseq [[value reason] [[nil :not-a-map] [(->Stats :inspected 0 0) :not-a-map]
                          [{:status :failed :reason "secret"} :invalid-value]
                          [(assoc zero-stats :raw (Object.)) :unsupported-field]]]
    (let [e (request-fixtures/error #(history/report intent [value]))]
      (is (= :invalid-input (:kind e)))
      (is (= reason (:reason e)))
      (is (< (count (pr-str e)) 150))))
  (is (= [:outcomes 0 :reason]
         (:path (request-fixtures/error #(history/report intent [{:status :failed :reason "secret"}])))))
  (is (= [:provider]
         (:path (request-fixtures/error #(history/report (dissoc intent :provider) [(Object.)])))))
  (let [secret (apply str (repeat 10000 "private"))
        e (request-fixtures/error #(history/validate! (assoc valid-report secret secret)))]
    (is (= {:kind :contract :path [] :reason :unsupported-field} e))))
