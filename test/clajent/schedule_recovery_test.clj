(ns clajent.schedule-recovery-test
  (:require [clajent.schedule :as schedule] [clajent.run :as run]
            [clajent.internal.toolkit :as t] [clajent.internal.schedule-store :as store] [clajent.internal.process :as process]
            [clajent.run-test :refer [collect wait-for]]
            [clajent.tools-test-support :refer [with-directory error-data]]
            [clojure.java.io :as io] [clojure.test :refer [deftest is]])
  (:import [java.nio.file Files] [java.nio.file.attribute FileAttribute]))
(def rid "11111111-1111-4111-8111-111111111111")
(def other "22222222-2222-4222-8222-222222222222")
(defn entry [] {:id :job :task :work :input {:n 1} :at-ms 0 :every-ms 10
               :next-at-ms 0 :enabled? true :active? false :launch-count 0 :skipped-count 0})
(defn doc [s] {:format :clajent.schedule/v1 :schedules [s]})
(defn active [] (assoc (entry) :last-run-id rid :active? true :launch-count 1 :next-at-ms 10))
(defn terminal [] {:format :clajent/run-v1 :id rid :name ":job" :input {:n 1}
                  :status :completed :finished-at "2026-10-21T00:00:00Z" :journal nil})
(defn fact [d & [opts]] (first (:schedules (schedule/reconcile d (or opts {})))))

(deftest checkpoint-and-restore-are-passive-and-do-not-persist-host-state
  (let [calls (atom []) handlers {:work (fn [_ input] (swap! calls conj input) input)}
        s (schedule/create {:clock (constantly 100) :handlers handlers})]
    (try
      (schedule/add! s {:id :z :task :work :input [1] :at-ms 0})
      (schedule/add! s {:id :a :task :work :at-ms 0 :every-ms 10})
      (let [saved (schedule/checkpoint s) restored (schedule/restore saved {:handlers handlers :clock (constantly 100)})]
        (try
          (is (= [:a :z] (mapv :id (:schedules saved))))
          (is (= [:never-started :never-started] (mapv :state (:schedules (schedule/reconcile saved)))))
          (is (every? #(not-any? (set (keys %)) [:clock :handlers :timer :recovery]) (:schedules saved)))
          (is (= [] (schedule/tick! restored)))
          (is (empty? @calls))
          (is (false? (:timer-enabled? (schedule/snapshot restored))))
          (is (every? #(and (false? (:enabled? %)) (false? (:active? %)))
                      (vals (:schedules (schedule/snapshot restored)))))
          (is (nil? (schedule/run-handle restored :a)))
          (is (= :invalid-input (:kind (error-data #(schedule/resume! restored :a)))))
          (is (= :never-started (:state (fact (schedule/checkpoint restored)))))
          (finally (schedule/close! restored))))
      (finally (schedule/close! s)))))

(deftest unknown-is-preserved-without-evidence-even-through-a-second-checkpoint
  (let [calls (atom 0) restored (schedule/restore (doc (active)) {:handlers {:work (fn [_ _] (swap! calls inc))}
                                                                :clock (constantly 100)})]
    (try
      (is (= :unknown (get-in (schedule/snapshot restored) [:reconciliation :schedules 0 :state])))
      (is (true? (get-in (schedule/snapshot restored) [:schedules :job :attention?])))
      (is (= :unknown (:state (fact (schedule/checkpoint restored)))))
      (is (= [] (schedule/tick! restored)))
      (is (= :invalid-input (:kind (error-data #(schedule/resume! restored :job {:missed :coalesce})))))
      (is (= :invalid-input (:kind (error-data #(schedule/resume! restored :job {:acknowledge-unknown? true})))))
      (is (zero? @calls))
      (schedule/resume! restored :job {:missed :skip :acknowledge-unknown? true})
      (is (= 110 (get-in (schedule/snapshot restored) [:schedules :job :next-at-ms])))
      (is (= 10 (get-in (schedule/snapshot restored) [:schedules :job :skipped-count])))
      (is (= [] (schedule/tick! restored)))
      (is (zero? @calls))
      (finally (schedule/close! restored)))))

(deftest terminal-evidence-is-explicit-and-matches-the-latest-run-and-input
  (let [d (doc (active)) result (terminal)]
    (is (= :terminal (:state (fact d {:results {:job result}}))))
    (is (= :completed (:status (fact d {:results {:job result}}))))
    (doseq [bad [(assoc result :id other) (assoc result :name "different")
                 (assoc result :input [2]) (assoc result :status :running)
                 (dissoc result :finished-at) (assoc result :format :other)]]
      (is (some? (error-data #(schedule/reconcile d {:results {:job bad}})))))
    (is (some? (error-data #(schedule/reconcile d {:results {:other result}}))))
    (let [s (schedule/restore d {:handlers {:work (fn [_ _] :not-called)} :results {:job result}})]
      (try
        (is (= :terminal (:state (fact (schedule/checkpoint s)))))
        (is (= [] (schedule/tick! s)))
        (is (nil? (schedule/run-handle s :job)))
        (finally (schedule/close! s))))))

(deftest older-terminal-evidence-and-launch-errors-do-not-imply-current-success
  (let [summary (dissoc (terminal) :format :name :input)
        newer (assoc (active) :last-run-id other :last-run summary)]
    (is (= :unknown (:state (fact (doc newer)))))
    (is (= :unknown (:state (fact (doc (assoc (entry) :error {:message "launch failed"}))))))
    (is (= :unknown (:state (fact (doc (assoc (active) :error {:message "launch failed"}))
                                {:results {:job (terminal)}}))))
    (is (some? (error-data #(schedule/reconcile (doc (assoc newer :active? false))
                                              {:results {:job (terminal)}})))))
  (let [saved (assoc (active) :active? false :last-run (dissoc (terminal) :format :name :input))]
    (is (some? (error-data #(schedule/reconcile (doc saved)
                                              {:results {:job (assoc (terminal) :status :failed)}}))))))

(deftest journal-errors-remain-incomplete-terminal-evidence-and-attention
  (let [result (assoc (terminal) :journal-error {:message "lost transition"})
        s (schedule/restore (doc (active)) {:handlers {:work (fn [_ _] nil)} :results {:job result}})]
    (try
      (let [r (fact (schedule/checkpoint s))]
        (is (= :terminal (:state r)))
        (is (= :completed (:status r)))
        (is (= :incomplete (:persistence r)))
        (is (:attention? r)))
      (is (= {:message "lost transition"} (get-in (schedule/checkpoint s) [:schedules 0 :last-run :journal-error])))
      (finally (schedule/close! s)))))

(deftest restored-coalesce-keeps-cadence-and-ordinary-overlap-rules
  (let [clock (atom 95) entered (promise) release (promise) calls (atom 0)
        s (schedule/restore (doc (entry)) {:clock #(deref clock)
                                        :handlers {:work (fn [_ _] (swap! calls inc) (deliver entered true) @release)}})]
    (try
      (schedule/resume! s :job {:missed :coalesce})
      (let [receipt (first (schedule/tick! s))]
        (is (= {:id :job :action :started :scheduled-at-ms 0 :coalesced 9} (dissoc receipt :run-id)))
        (is (= (:run-id receipt) (get-in (schedule/snapshot s) [:schedules :job :last-run-id]))))
      (is (= true (deref entered 5000 ::missing)))
      (reset! clock 125)
      (is (= [{:id :job :action :skipped :occurrences 3}] (schedule/tick! s)))
      (is (= 1 @calls))
      (is (= 130 (get-in (schedule/snapshot s) [:schedules :job :next-at-ms])))
      (deliver release :done) (collect (schedule/run-handle s :job))
      (finally (deliver release :done) (schedule/close! s {:cancel? true})))))

(deftest restored-skip-can-exhaust-an-overdue-one-shot-without-running-it
  (let [calls (atom 0) s (schedule/restore (doc (dissoc (entry) :every-ms))
                                        {:clock (constantly 100) :handlers {:work (fn [_ _] (swap! calls inc))}})]
    (try
      (is (false? (:enabled? (schedule/resume! s :job {:missed :skip}))))
      (is (= 1 (get-in (schedule/snapshot s) [:schedules :job :skipped-count])))
      (is (= [] (schedule/tick! s)))
      (is (zero? @calls))
      (is (some? (error-data #(schedule/resume! s :job {:missed :coalesce}))))
      (finally (schedule/close! s)))))

(defn reject! [f] (is (some? (error-data f))))

(deftest invalid-definitions-handlers-results-and-options-never-launch
  (let [calls (atom 0) handlers {:work (fn [_ _] (swap! calls inc))} d (doc (entry))]
    (doseq [bad [(assoc d :format :other) (assoc d :extra 1) (assoc d :schedules [(entry) (entry)])
                 (doc (dissoc (entry) :input)) (doc (assoc (entry) :next-at-ms 7))
                 (doc (assoc (entry) :active? true)) (doc (assoc (entry) :launch-count 1))
                 (doc (assoc (entry) :enabled? nil)) (doc (assoc (entry) :input (fn [] :bad)))
                 (doc (assoc (entry) :input (with-meta [] {:bad true})))]]
      (reject! #(schedule/restore bad {:handlers handlers})))
    (reject! #(schedule/restore d {:handlers {}}))
    (reject! #(schedule/restore d {:handlers {:work :not-function}}))
    (reject! #(schedule/restore d {:handlers handlers :unknown true}))
    (is (zero? @calls))))

(deftest immutable-checkpoint-storage-is-strict-bounded-and-roundtrips-edn
  (with-directory
    (fn [dir]
      (let [path (str dir "/saved.edn")
            d (doc (assoc (entry) :input [\[ \" \newline #uuid "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
                                         #inst "2026-10-21T00:00:00.000Z" (list (symbol "a") (symbol "b")) #{:x}]))]
        (is (= d (binding [*print-length* 1 *print-level* 1 *print-meta* true] (schedule/save! d path))))
        (is (= d (schedule/read-file path)))
        (is (= :checkpoint-exists (:kind (error-data #(schedule/save! d path)))))
        (let [size (alength (Files/readAllBytes (.toPath (io/file path))))]
          (is (= d (schedule/read-file path {:max-bytes size})))
          (is (= :checkpoint-too-large (:kind (error-data #(schedule/read-file path {:max-bytes (dec size)}))))))
        (is (= :checkpoint-too-large (:kind (error-data #(schedule/save! d (str dir "/small.edn") {:max-bytes 1})))))
        (is (false? (.exists (io/file dir "small.edn"))))
        (is (= #{"saved.edn"} (set (map #(.getName %) (.listFiles (io/file dir))))))
        (doseq [text ["" "{} {}" "#unknown {}" "#=(System/exit 0)" "{:format :bad}" "["
                      (str (apply str (repeat 40 "[")) (apply str (repeat 40 "]")))]]
          (spit (str dir "/invalid.edn") text)
          (reject! #(schedule/read-file (str dir "/invalid.edn"))))
        (Files/write (.toPath (io/file dir "bad-utf8.edn")) (byte-array [(unchecked-byte 0xff)])
                     (make-array java.nio.file.OpenOption 0))
        (is (= :invalid-checkpoint-encoding (:kind (error-data #(schedule/read-file (str dir "/bad-utf8.edn"))))))
        (reject! #(schedule/read-file "relative.edn"))
        (reject! #(schedule/read-file (str dir "/../saved.edn")))
        (Files/createSymbolicLink (.toPath (io/file dir "link.edn")) (.toPath (io/file path)) (make-array FileAttribute 0))
        (reject! #(schedule/read-file (str dir "/link.edn")))
        (Files/createSymbolicLink (.toPath (io/file dir "ancestor")) (.toPath (io/file dir)) (make-array FileAttribute 0))
        (reject! #(schedule/read-file (str dir "/ancestor/saved.edn")))
        (is (= d (schedule/read-file path)))))))

(deftest supplied-terminal-evidence-does-not-erase-an-earlier-persistence-error
  (let [saved (assoc (active) :active? false :last-run
                     (assoc (dissoc (terminal) :format :name :input) :journal-error {:message "earlier loss"}))
        s (schedule/restore (doc saved) {:handlers {:work (fn [_ _] nil)} :results {:job (terminal)}})]
    (try
      (is (= :incomplete (:persistence (fact (schedule/checkpoint s)))))
      (is (= {:message "earlier loss"} (get-in (schedule/checkpoint s) [:schedules 0 :last-run :journal-error])))
      (finally (schedule/close! s)))))

(deftest validation-caps-and-invalid-resume-policies-do-not-start-work
  (let [d (doc (entry))]
    (reject! #(schedule/reconcile (assoc d :schedules (mapv (fn [n] (assoc (entry) :id (str n))) (range 1025)))))
    (reject! #(schedule/reconcile (doc (assoc (entry) :input (vec (repeat 10001 nil))))))
    (reject! #(schedule/reconcile (doc (assoc (entry) :input (vec (repeat 10 (vec (repeat 10000 nil))))))))
    (reject! #(schedule/reconcile (doc (assoc (entry) :input (nth (iterate vector nil) 40))))))
  (let [calls (atom 0) s (schedule/restore (doc (entry)) {:clock (constantly nil) :handlers {:work (fn [_ _] (swap! calls inc))}})]
    (try
      (reject! #(schedule/resume! s :job {:missed :catch-up}))
      (reject! #(schedule/resume! s :job {:missed :skip :acknowledge-unknown? :yes}))
      (reject! #(schedule/resume! s :job {:missed :skip}))
      (is (false? (get-in (schedule/snapshot s) [:schedules :job :enabled?])))
      (is (zero? @calls))
      (finally (schedule/close! s)))))

(deftest exact-data-bounds-are-admitted-and-one-over-is-rejected
  (let [count-nodes #(count (tree-seq coll? (fn [x] (if (map? x) (mapcat identity x) x)) %))
        base (doc (assoc (entry) :input (vec (repeat 10 []))))
        remaining (- 100000 (count-nodes base)) q (quot remaining 10) r (rem remaining 10)
        exact (assoc-in base [:schedules 0 :input]
                        (mapv #(vec (repeat (+ q (if (< % r) 1 0)) nil)) (range 10)))
        over (update-in exact [:schedules 0 :input 0] conj nil)]
    (is (= 100000 (count-nodes exact)))
    (is (= :never-started (:state (fact exact))))
    (is (= :node-limit (:reason (error-data #(schedule/reconcile over))))))
  (is (= 1024 (count (:schedules (schedule/reconcile {:format :clajent.schedule/v1
                                                      :schedules (mapv #(assoc (entry) :id (str %)) (range 1024))})))))
  (is (= :never-started (:state (fact (doc (assoc (entry) :input (vec (repeat 10000 nil))))))))
  (is (= :never-started (:state (fact (doc (assoc (entry) :input (nth (iterate vector nil) 28)))))))
  (is (= :depth-limit (:reason (error-data #(schedule/reconcile (doc (assoc (entry) :input (nth (iterate vector nil) 29)))))))))

(deftest reconciliation-does-not-read-the-wall-clock
  (let [calls (atom 0)]
    (with-redefs [t/now (fn [] (swap! calls inc) "2026-10-21T00:00:00Z")]
      (is (= :terminal (:state (fact (doc (active)) {:results {:job (terminal)}})))))
    (is (zero? @calls))))

(deftest checkpoint-order-is-independent-of-caller-printer-bindings
  (let [s (schedule/create {:handlers {:work (fn [_ _] nil)}})]
    (try
      (schedule/add! s {:id :x :task :work :at-ms 0})
      (schedule/add! s {:id ":x" :task :work :at-ms 0})
      (is (= (schedule/checkpoint s) (binding [*print-readably* false] (schedule/checkpoint s))))
      (finally (schedule/close! s)))))

(deftest automatically-captured-error-data-cannot-block-a-checkpoint
  (doseq [payload [(with-meta [] {:source true}) (vec (repeat 10001 nil)) (nth (iterate vector nil) 40)]]
    (let [s (schedule/create {:clock (constantly 0) :handlers {:work (fn [_ _] (throw (ex-info "captured" {:payload payload})))}})]
      (try
        (schedule/add! s {:id :job :task :work :at-ms 0})
        (schedule/tick! s)
        (let [result (collect (schedule/run-handle s :job))]
          (is (= :failed (:status result)))
          (is (= payload (get-in result [:error :data :payload]))))
        (let [d (schedule/checkpoint s)]
          (is (= :terminal (:state (fact d))))
          (is (= :checkpoint-summary (get-in d [:schedules 0 :last-run :error :data-omitted]))))
        (finally (schedule/close! s))))))

(deftest a-new-owned-run-supersedes-live-recovery-admission-flags
  (let [s (schedule/restore (doc (active)) {:clock (constantly 20) :handlers {:work (fn [_ _] :new-result)}})]
    (try
      (schedule/resume! s :job {:missed :coalesce :acknowledge-unknown? true})
      (schedule/tick! s) (collect (schedule/run-handle s :job))
      (schedule/pause! s :job)
      (is (:enabled? (schedule/resume! s :job)))
      (is (= :terminal (:state (fact (schedule/checkpoint s)))))
      (is (= :unknown (get-in (schedule/snapshot s) [:reconciliation :schedules 0 :state])))
      (finally (schedule/close! s)))))

(deftest tick-receipt-order-is-independent-of-caller-printer-bindings
  (let [make-owner (fn [] (let [s (schedule/create {:clock (constantly 0) :handlers {:work (fn [_ _] nil)}})]
                           (doseq [id [:x ":x"]] (schedule/add! s {:id id :task :work :at-ms 0})) s))
        a (make-owner) b (make-owner)]
    (try
      (is (= (mapv :id (schedule/tick! a)) (binding [*print-readably* false] (mapv :id (schedule/tick! b)))))
      (finally (schedule/close! a {:cancel? true}) (schedule/close! b {:cancel? true})))))

(deftest unrelated-large-result-values-are-not-reconciliation-evidence
  (is (= :terminal (:state (fact (doc (active))
                               {:results {:job (assoc (terminal) :value (vec (repeat 10001 nil))
                                                     :tasks (with-meta {} {:source true}))}})))))

(deftest diagnostic-text-is-bounded-with-explicit-loss-markers
  (let [message (str (apply str (repeat 1023 "x")) "😀tail")
        s (schedule/create {:clock (constantly 0) :handlers {:work (fn [_ _] (throw (ex-info message {:payload :retained})))}})]
    (try
      (schedule/add! s {:id :job :task :work :at-ms 0}) (schedule/tick! s)
      (is (= message (get-in (collect (schedule/run-handle s :job)) [:error :message])))
      (let [d (schedule/checkpoint s) error (get-in d [:schedules 0 :last-run :error])]
        (is (= 1023 (count (:message error))))
        (is (:message-truncated? error))
        (is (= :checkpoint-summary (:data-omitted error)))
        (with-directory (fn [dir] (let [path (str dir "/diagnostic.edn")]
                                   (schedule/save! d path) (is (= d (schedule/read-file path)))))))
      (finally (schedule/close! s)))))

(deftest carriage-return-comments-cannot-hide-depth-from-preflight
  (with-directory
    (fn [dir]
      (let [path (str dir "/comment-depth.edn") original clojure.edn/read]
        (doseq [ending ["\n" "\r" "\r\n"]]
          (spit path (str "; comment" ending (apply str (repeat 5000 "[")) (apply str (repeat 5000 "]"))))
          (let [reads (atom 0)
                result (with-redefs [clojure.edn/read (fn [& args] (swap! reads inc) (apply original args))]
                         (try (schedule/read-file path)
                              (catch Throwable e (merge {:class (.getName (class e))} (ex-data e)))))]
            (is (= :depth-limit (:reason result)))
            (is (zero? @reads) "Reject excessive nesting before invoking the EDN reader"))
          (spit path (str "; valid comment" ending (pr-str (doc (entry)))))
          (is (= (doc (entry)) (schedule/read-file path))))
        (spit path (pr-str (doc (entry))))
        ;; Babashka's native image cannot construct StackOverflowError through
        ;; reflection. Real preflight rejection above runs on both runtimes;
        ;; this independent reader-failure injection is JVM-only.
        (when-not (System/getProperty "babashka.version")
          (let [result (with-redefs [clojure.edn/read (fn [& _] (throw (StackOverflowError. "reader fixture")))]
                         (try (schedule/read-file path)
                              (catch Throwable e (merge {:class (.getName (class e))} (ex-data e)))))]
            (is (= :invalid-checkpoint-encoding (:kind result)))
            (is (= :reader-stack-limit (:reason result)))))))))

(defn checkpoint-diagnostic [error-key error]
  (let [record (assoc (dissoc (terminal) :format :name :input) error-key error)
        s (schedule/restore (doc (assoc (active) :active? false :last-run record))
                            {:handlers {:work (fn [_ _] :unexpected)}})]
    (try (get-in (schedule/checkpoint s) [:schedules 0 :last-run error-key])
         (finally (schedule/close! s)))))

(deftest summarized-diagnostic-markers-do-not-invent-omitted-data
  (let [first (checkpoint-diagnostic :error {:class "Failure" :message (apply str (repeat 1200 "x"))})
        second (checkpoint-diagnostic :error first)]
    (is (:message-truncated? first))
    (is (not (contains? first :data-omitted)))
    (is (= first second)))
  (let [first (checkpoint-diagnostic :error {:message "failure" :data {:original true}})]
    (is (= :checkpoint-summary (:data-omitted first)))
    (is (= first (checkpoint-diagnostic :error first)))))

(deftest diagnostic-field-loss-and-journal-error-bounds-are-explicit
  (let [lone (String. (char-array [(char 0xD800)]))
        error (checkpoint-diagnostic :error {:class (apply str (repeat 1200 "C")) :message lone})
        journal (checkpoint-diagnostic :journal-error {:message (apply str (repeat 1200 "j"))})
        nontext (checkpoint-diagnostic :error {:class 42 :message {:not :text}})]
    (is (= 1024 (count (:class error))))
    (is (:class-truncated? error))
    (is (:message-encoding-loss? error))
    (is (not= lone (:message error)))
    (is (= error (checkpoint-diagnostic :error error)))
    (is (= 1024 (count (:message journal))))
    (is (:message-truncated? journal))
    (is (= journal (checkpoint-diagnostic :journal-error journal)))
    (is (= :checkpoint-summary (:data-omitted nontext)))
    (is (not-any? #(contains? nontext %) [:class :message]))))

(deftest recursive-reader-prefixes-and-adjacent-characters-are-preflighted
  (with-directory
    (fn [dir]
      (let [path (str dir "/reader-prefix.edn") original clojure.edn/read
            deep (str (apply str (repeat 5000 "[")) (apply str (repeat 5000 "]")))
            cases [(str (apply str (repeat 5000 "^:x ")) "[]")
                   (str (apply str (repeat 5000 "#^:x ")) "[]")
                   (str (apply str (repeat 5000 "#tag ")) "0")
                   (str (apply str (repeat 5000 "#_ ")) "0")
                   (str (apply str (repeat 5000 "#uuid ")) "\"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa\"")
                   (str (apply str (repeat 5000 "#inst ")) "\"2026-10-21T00:00:00Z\"")
                   (str (apply str (repeat 5000 "## ")) "Inf")
                   (str (apply str (repeat 5000 "#: ")) "scope {}")
                   (str "[\\a\\\"" deep "]")
                   (str "[" (apply str (repeat 64 "\\a\\]")) deep "]")
                   (str "[1#_" deep "]")]]
        (doseq [text cases]
          (spit path text)
          (let [reads (atom 0)
                result (with-redefs [clojure.edn/read (fn [& args] (swap! reads inc) (apply original args))]
                         (try (schedule/read-file path)
                              (catch Throwable e {:kind (:kind (ex-data e)) :reason (:reason (ex-data e))})))]
            (is (some? result))
            (is (zero? @reads) "No recursive reader admission for unsupported prefixes or hidden depth")))))))

(deftest supported-edn-spellings-and-nil-diagnostics-keep-their-meaning
  (with-directory
    (fn [dir]
      (let [path (str dir "/literal.edn")
            d (doc (assoc (entry) :input [(symbol "a#_b") (symbol "ns/x#y") \^ \\ \#
                                         Double/POSITIVE_INFINITY Double/NEGATIVE_INFINITY]))]
        (is (= d (schedule/save! d path)))
        (is (= d (schedule/read-file path))))
      (let [path (str dir "/namespaced.edn")
            text (clojure.string/replace (pr-str (doc (assoc (entry) :input nil)))
                                        ":input nil" ":input #:scope{:key 1}")]
        (spit path text)
        (is (= (doc (assoc (entry) :input {:scope/key 1})) (schedule/read-file path))))
      (let [path (str dir "/tagged.edn")
            text (clojure.string/replace (pr-str (doc (assoc (entry) :input nil))) ":input nil"
                                        ":input [#uuid ; tag comment\r\"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa\" #inst \"2026-10-21T00:00:00.000Z\"]")]
        (spit path text)
        (is (= (doc (assoc (entry) :input [#uuid "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa" #inst "2026-10-21T00:00:00.000Z"]))
               (schedule/read-file path))))))
  (is (not (contains? (checkpoint-diagnostic :error {:class "Failure" :message "plain" :data nil}) :data-omitted)))
  (is (not (contains? (checkpoint-diagnostic :error {:class "Failure" :message nil :data nil}) :data-omitted))))
