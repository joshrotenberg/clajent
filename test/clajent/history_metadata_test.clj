(ns clajent.history-metadata-test
  (:require [clojure.test :refer [deftest is]]
            [clajent.internal.history-metadata :as metadata]
            [clajent.internal.history-data :as report]
            [clajent.history-data-test :as report-fixtures]
            [clajent.history-request-test :as request-fixtures])
  (:import (java.io IOException)
           (java.nio.file Files LinkOption)
           (java.nio.file.attribute BasicFileAttributes FileAttribute FileTime)))

(def intent {:provider :claude :mode :filename-and-stat :files ["/fixture/a.jsonl" "/fixture/b.jsonl"]
             :limits {:max-files 2}})
(defn- path [root name] (.resolve root ^String name))
(defn- cleanup! [root]
  (with-open [stream (Files/walk root (make-array java.nio.file.FileVisitOption 0))]
    (doseq [p (reverse (sort-by #(.getNameCount %) (iterator-seq (.iterator stream))))]
      (Files/deleteIfExists p))))
(defmacro with-directory [[root] & body]
  `(let [~root (Files/createTempDirectory "clajent-history-stat-" (make-array FileAttribute 0))]
     (try ~@body (finally (cleanup! ~root)))))
(defn- attributes [p]
  (Files/readAttributes p BasicFileAttributes (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])))
(def returned {:status :returned :method :basic-attributes-no-follow-leaf :report report-fixtures/valid-report})
(def stopped {:status :stopped :method :basic-attributes-no-follow-leaf :reason :caller-interrupted
              :report (report/report report-fixtures/intent [{:status :not-inspected :reason :not-attempted}])})
(defrecord Result [status method report])
(def cases
  [[returned true] [stopped true]
   [(assoc returned :report (report/report report-fixtures/intent [{:status :failed :reason :invalid-path}])) true]
   [(assoc stopped :report (report/report report-fixtures/intent [{:status :failed :reason :interrupted}])) true]
   [nil false] [{} false] [(map->Result returned) false]
   [(assoc returned :method :read-transcript) false]
   [(assoc returned :reason nil) false]
   [(assoc returned :raw (Object.)) false]
   [(assoc returned :report nil) false]
   [(assoc returned :report (:report stopped)) false]
   [(assoc returned :report (report/report report-fixtures/intent [{:status :failed :reason :interrupted}])) false]
   [(dissoc stopped :reason) false]
   [(assoc stopped :reason :native-interrupted) false]
   [(assoc stopped :report (:report returned)) false]
   [(assoc stopped :report (report/report (assoc report-fixtures/intent :files []) [])) false]])

(deftest real-disposable-files-empty-size-exact-times-duplicates-and-leaf-policy
  (with-directory [root]
    (let [zero (path root "non-uuid.jsonl") body (path root "body.jsonl")
          directory (path root "directory") leaf (path root "leaf.jsonl")
          parent (path root "parent-link") absent (path root "missing.jsonl")
          _ (Files/createFile zero (make-array FileAttribute 0))
          _ (Files/createDirectory directory (make-array FileAttribute 0))
          _ (spit (str body) "Synthetic private-looking JSON is not parsed: {not-json}")
          _ (Files/setLastModifiedTime zero (FileTime/fromMillis 0))
          _ (Files/createSymbolicLink leaf body (make-array FileAttribute 0))
          _ (Files/createSymbolicLink parent root (make-array FileAttribute 0))
          paths (mapv str [zero body zero directory leaf absent (path parent "body.jsonl")])
          expected-time (.toMillis (.lastModifiedTime (attributes zero)))
          expected-size (.size (attributes body))
          result (request-fixtures/no-effects
                  (metadata/inspect! (assoc intent :files paths :limits {:max-files 7})))
          entries (get-in result [:report :entries])]
      (is (= :returned (:status result)))
      (is (= paths (mapv #(get-in % [:source :path]) entries)))
      (is (= [:inspected :inspected :inspected :failed :failed :failed :inspected]
             (mapv #(get-in % [:file :status]) entries)))
      (is (= {:status :inspected :size-bytes 0 :modified-ms expected-time} (:file (first entries))))
      (is (= expected-size (get-in entries [1 :file :size-bytes])))
      (is (= (:file (first entries)) (:file (nth entries 2))))
      (is (= :nonregular (get-in entries [3 :file :reason])))
      (is (= :symlink (get-in entries [4 :file :reason])))
      (is (= :missing (get-in entries [5 :file :reason])))
      (is (= expected-size (get-in entries [6 :file :size-bytes])))
      (is (= :candidate (get-in entries [4 :identity :status])))
      (is (= :supplied-outcomes (get-in result [:report :evidence])))
      (is (= {:scope :supplied-files :files-requested 7 :files-attempted 7 :files-inspected 4
              :attempts-complete? true :complete? false} (get-in result [:report :coverage])))
      (is (nil? (metadata/check result)))
      (is (= "Synthetic private-looking JSON is not parsed: {not-json}" (slurp (str body))))
      (Files/delete zero)
      (is (= :missing (get-in (metadata/inspect! (assoc intent :files [(str zero)]))
                              [:report :entries 0 :file :reason]))))))

(deftest validation-before-any-stat-and-one-attempt-per-path-no-retry
  (let [calls (atom [])]
    (with-redefs-fn {#'metadata/read-attributes (fn [p] (swap! calls conj p) (throw (IOException. "private")))}
      (fn []
        (doseq [r [nil (dissoc intent :provider) (assoc intent :files ["relative"])
                   (assoc intent :limits {:max-files 1})]]
          (is (= :invalid-input (:kind (request-fixtures/error #(metadata/inspect! r))))))
        (is (empty? @calls))
        (let [r (request-fixtures/no-effects (metadata/inspect! intent))]
          (is (= (:files intent) @calls))
          (is (= [:io-error :io-error] (mapv #(get-in % [:file :reason]) (get-in r [:report :entries]))))
          (is (true? (get-in r [:report :coverage :attempts-complete?])))
          (is (false? (get-in r [:report :coverage :complete?]))))
        (reset! calls [])
        (let [r (metadata/inspect! (assoc intent :files []))]
          (is (empty? @calls))
          (is (= 0 (get-in r [:report :coverage :files-requested])))
          (is (true? (get-in r [:report :coverage :complete?]))))))))

(deftest exact-exception-classification-and-bounded-unknown-errors
  (doseq [[classes reason]
          [[["custom.Subclass" "java.nio.file.AccessDeniedException" "java.io.IOException"] :denied]
           [["java.nio.file.NoSuchFileException"] :missing]
           [["custom.Subclass" "java.io.InterruptedIOException"] :interrupted]
           [["java.nio.channels.ClosedByInterruptException"] :interrupted]
           [["java.nio.file.FileSystemLoopException"] :io-error]
           [["java.io.IOException"] :io-error]]]
    (is (= reason (#'metadata/io-reason classes))))
  (with-redefs-fn {#'metadata/read-attributes (fn [_] (throw (SecurityException. "private")))}
    #(is (= [:denied :denied] (mapv (fn [e] (get-in e [:file :reason]))
                                  (get-in (metadata/inspect! intent) [:report :entries])))))
  (let [calls (atom 0) secret (apply str (repeat 10000 "private"))]
    (with-redefs-fn {#'metadata/read-attributes (fn [_] (swap! calls inc) (throw (IllegalStateException. secret)))}
      (fn []
        (let [e (request-fixtures/error #(metadata/inspect! intent))]
          (is (= {:kind :history-inspection :reason :unexpected-filesystem-error :path [:files 0]
                  :files-attempted 1 :inspection-effects :unknown} e))
          (is (< (count (pr-str e)) 200))
          (is (= 1 @calls)))))))

(deftest local-caller-interruption-retains-outcomes-and-flag-without-next-call
  (let [calls (atom 0)]
    (try
      (.interrupt (Thread/currentThread))
      (let [r (with-redefs-fn {#'metadata/read-attributes (fn [_] (swap! calls inc))}
                #(metadata/inspect! intent))
            flag (.isInterrupted (Thread/currentThread))]
        (Thread/interrupted)
        (is flag)
        (is (= 0 @calls))
        (is (= :stopped (:status r)))
        (is (= :caller-interrupted (:reason r)))
        (is (= 0 (get-in r [:report :coverage :files-attempted])))
        (is (= [:not-inspected :not-inspected]
               (mapv #(get-in % [:file :status]) (get-in r [:report :entries])))))
      (finally (Thread/interrupted))))
  (let [calls (atom 0)]
    (try
      (let [r (with-redefs-fn {#'metadata/read-attributes (fn [_] (swap! calls inc) (throw (InterruptedException. "local")))}
                #(metadata/inspect! intent))
            flag (.isInterrupted (Thread/currentThread))]
        (Thread/interrupted)
        (is flag)
        (is (= 1 @calls))
        (is (= :stopped (:status r)))
        (is (= [:interrupted :not-attempted] (mapv #(get-in % [:file :reason]) (get-in r [:report :entries]))))
        (is (= 1 (get-in r [:report :coverage :files-attempted]))))
      (finally (Thread/interrupted))))
  (with-directory [root]
    (let [p (Files/createFile (path root "a.jsonl") (make-array FileAttribute 0))
          attr (attributes p) calls (atom 0)]
      (try
        (let [r (with-redefs-fn {#'metadata/read-attributes (fn [_] (swap! calls inc) (.interrupt (Thread/currentThread)) attr)}
                  #(metadata/inspect! intent))
              flag (.isInterrupted (Thread/currentThread))]
          (Thread/interrupted)
          (is flag)
          (is (= 1 @calls))
          (is (= [:inspected :not-inspected] (mapv #(get-in % [:file :status]) (get-in r [:report :entries]))))
          (is (= 1 (get-in r [:report :coverage :files-inspected])))
          (is (false? (get-in r [:report :coverage :complete?]))))
        (finally (Thread/interrupted))))))

(deftest closed-operation-report-shape-and-current-method-scope
  (doseq [[value valid?] cases]
    (is (= valid? (nil? (request-fixtures/no-effects (metadata/check value)))))
    (if valid?
      (is (identical? value (metadata/validate! value)))
      (let [e (request-fixtures/error #(metadata/validate! value))]
        (is (= :contract (:kind e)))
        (is (< (count (pr-str e)) 200))))))

(deftest nio-invalid-paths-stay-entries-and-do-not-abort-later-stats
  (with-directory [root]
    (let [valid (str (Files/createFile (path root "valid.jsonl") (make-array FileAttribute 0)))]
      (doseq [provider [:claude :codex] character [(char 55296) (char 56320)]]
        (let [bad (str root "/invalid-" character ".jsonl")
              paths [bad valid bad]
              r (request-fixtures/no-effects
                 (metadata/inspect! (assoc intent :provider provider :files paths :limits {:max-files 3})))]
          (is (= :returned (:status r)))
          (is (= paths (mapv #(get-in % [:source :path]) (get-in r [:report :entries]))))
          (is (= [{:status :failed :reason :invalid-path}
                  {:status :inspected :size-bytes 0 :modified-ms (.toMillis (.lastModifiedTime (attributes (.toPath (java.io.File. valid)))))}
                  {:status :failed :reason :invalid-path}]
                 (mapv :file (get-in r [:report :entries]))))
          (is (= {:scope :supplied-files :files-requested 3 :files-attempted 3 :files-inspected 1
                  :attempts-complete? true :complete? false} (get-in r [:report :coverage])))
          (is (nil? (metadata/check r)))
          (is (not (.isInterrupted (Thread/currentThread)))))))))

(deftest illegal-argument-message-is-not-native-path-classification
  (let [calls (atom 0)]
    (with-redefs-fn {#'metadata/read-attributes (fn [_]
                                               (swap! calls inc)
                                               (throw (IllegalArgumentException. "java.nio.file.InvalidPathException: private")))}
      (fn []
        (let [e (request-fixtures/error #(metadata/inspect! intent))]
          (is (= {:kind :history-inspection :reason :unexpected-filesystem-error :path [:files 0]
                  :files-attempted 1 :inspection-effects :unknown} e))
          (is (= 1 @calls))
          (is (< (count (pr-str e)) 200)))))))
