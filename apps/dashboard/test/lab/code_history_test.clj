(ns lab.code-history-test
  (:require [clajent.core :as agent]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [lab.clajent-project :as storage]
            [lab.code-history :as history]
            [lab.code-runtime :as runtime]
            [lab.code-work :as work])
  (:import (java.nio.file Files LinkOption)
           (java.nio.file.attribute FileAttribute)))

(defn- fixture [f]
  (let [root (.toFile (Files/createTempDirectory "clajent-history-" (make-array FileAttribute 0)))]
    (try (f root)
         (finally
           ;; Files/walk does not follow links; cleanup cannot visit link targets.
           (with-open [paths (Files/walk (.toPath root) (make-array java.nio.file.FileVisitOption 0))]
             (doseq [path (reverse (sort-by #(.getNameCount %) (iterator-seq (.iterator paths))))]
               (Files/deleteIfExists path)))))))

(defn- id [n] (format "00000000-0000-0000-0000-%012d" n))
(defn- write! [root path text]
  (let [file (io/file root path)] (io/make-parents file) (spit file text) file))
(defn- record! [home n state]
  (write! home (str (id n) "/work.edn") (pr-str state)))
(defn- rows [home current] (:rows (history/recent (str home) current)))
(defn- link! [link target]
  (io/make-parents link)
  (Files/createSymbolicLink (.toPath link) (.toPath target) (make-array FileAttribute 0)))
(defn- forbidden [& _] (throw (AssertionError. "Read-only history attempted an effect")))

(deftest newest-created-first-with-id-ties-unknown-last-and-limit-after-exclusion
  (fixture
    (fn [home]
      (doseq [n (range 1 13)]
        (record! home n {:status :accepted :created-at (format "2026-10-%02dT00:00:00Z" n)}))
      (record! home 13 {:status :failed})
      (record! home 14 {:status :rejected :created-at "unknown"})
      (is (= (mapv id (range 11 1 -1)) (mapv :id (rows home (id 12)))))
      (is (= (mapv id (range 12 2 -1)) (mapv :id (rows home nil))))))
  (fixture
    (fn [home]
      (doseq [[n date] [[3 nil] [2 "bad"] [9 "2026-10-10T00:00:00Z"]
                        [8 "2026-10-10T01:00:00+01:00"] [7 "2026-10-10T00:00:00.001Z"]]]
        (record! home n {:status :ready :created-at date}))
      (is (= (mapv id [7 8 9 2 3]) (mapv :id (rows home nil)))))))

(deftest legacy-records-use-submission-id-and-bounded-acceptance-with-no-raw-state
  (fixture
    (fn [home]
      (record! home 1 {:id "different-internal-work-id" :status :accepted
                       :task {:acceptance (str "  Legacy\n acceptance  " (apply str (repeat 300 "x")))}
                       :created-at "2026-10-01T00:00:00Z" :finished-at "2026-10-01T01:00:00Z"
                       :retained {:commit "abcdef0123456789abcdef0123456789abcdef01" :diff "private diff"}
                       :review {"summary" "private review"} :calls [{:raw "private turn"}]
                       :checkout {:directory "/private/path"}})
      (let [result (first (rows home nil))]
        (is (= (id 1) (:id result)))
        (is (= :accepted (:status result)))
        (is (= "abcdef0" (:candidate-commit result)))
        (is (= "2026-10-01T01:00:00Z" (:finished-at result)))
        (is (= 240 (count (:acceptance result))))
        (is (.startsWith (:acceptance result) "Legacy acceptance "))
        (is (.endsWith (:acceptance result) "…"))
        (is (= #{:id :status :created-at :finished-at :acceptance :candidate-commit} (set (keys result)))))
      (record! home 2 {:status :failed :task {:acceptance "Short acceptance"}
                       :created-at {:bad "date"} :finished-at 0 :capture {:commit "1234567890abcdef"}})
      (let [result (second (rows home nil))]
        (is (= "Short acceptance" (:acceptance result)))
        (is (= "1234567" (:candidate-commit result)))
        (is (nil? (:created-at result)))
        (is (nil? (:finished-at result)))))))

(deftest corrupt-and-missing-records-are-identifiable-unavailable-rows
  (fixture
    (fn [home]
      (doseq [[n text] [[1 "{"] [2 "nil"] [3 "[]"] [4 "{}"]
                        [5 "{:status :ready} trailing"] [6 "{:status :made-up}"]
                        [7 "{:status :ready :task []}"]
                        [8 "{:status :ready :task {:acceptance []}}"]]]
        (write! home (str (id n) "/work.edn") text))
      (.mkdir (io/file home (id 9)))
      (.mkdirs (io/file home (id 10) "work.edn"))
      (let [result (rows home nil)]
        (is (= (mapv id (range 1 11)) (mapv :id result)))
        (is (every? #(= :unavailable (:status %)) result))
        (is (every? #(= "Work record unavailable." (:message %)) result)))
      (is (= 9 (count (rows home (id 1))))))))

(deftest discovery-is-direct-and-never-follows-directory-or-file-symlinks
  (fixture
    (fn [root]
      (let [home (io/file root "home") outside (io/file root "outside")]
        (.mkdir home)
        (record! outside 90 {:status :accepted :task {:acceptance "Must not be read"}})
        (link! (io/file home (id 1)) (io/file outside (id 90)))
        (link! (io/file home (id 2) "work.edn") (io/file outside (id 90) "work.edn"))
        (link! (io/file home (id 3)) (io/file outside "missing"))
        (link! (io/file home (id 4) "work.edn") (io/file outside "missing.edn"))
        (record! (io/file home "nested") 5 {:status :ready})
        (record! (io/file home (id 6) "worker") 7 {:status :ready})
        (write! home (id 8) "UUID-named regular file")
        (write! home "not-a-uuid/work.edn" "{:status :accepted}")
        (record! home 9 {:status :rejected})
        (let [result (rows home nil)]
          (is (= (mapv id [2 4 6 9]) (mapv :id result)))
          (is (= [:unavailable :unavailable :unavailable :rejected] (mapv :status result))))
        (link! (io/file root "linked-home") home)
        (is (some? (:error (history/recent (str (io/file root "linked-home")) nil))))))))

(deftest archived-running-phases-match-read-work-without-changing-the-owned-job
  (fixture
    (fn [root]
      (let [home (io/file root "home") repository (io/file root "repo")
            phases [:preparing :working :checking :reviewing :accepting]]
        (doseq [[n status] (map-indexed vector phases)]
          (record! home n {:status status})
          (is (= :interrupted (:status (work/read-work (str (io/file home (id n))))))))
        (record! home 10 {:status :working})
        (let [rt (runtime/runtime {:repository (str repository) :home (str home)})]
          ;; Model the already-owned current state without launching a job.
          (reset! (:record rt) {:id (id 10) :title "Owned" :work {:status :working}})
          (reset! (:handle rt) (Object.))
          (let [state (#'runtime/projection rt)]
            (is (= :working (get-in state [:current :status])))
            (is (:busy? state))
            (is (= (mapv id (range 5)) (mapv :id (get-in state [:recent-work :rows]))))
            (is (every? #(= :interrupted (:status %)) (get-in state [:recent-work :rows])))))))))

(defn- snapshot [root]
  (with-open [paths (Files/walk (.toPath root) (make-array java.nio.file.FileVisitOption 0))]
    (into {} (for [path (iterator-seq (.iterator paths))]
               [(str path) {:modified (Files/getLastModifiedTime path (make-array LinkOption 0))
                            :bytes (when (Files/isRegularFile path (make-array LinkOption 0))
                                     (vec (Files/readAllBytes path)))}]))))

(deftest reading-is-pure-and-empty-home-is-not-created
  (fixture
    (fn [root]
      (let [home (io/file root "home") missing (io/file root "missing")]
        (record! home 1 {:status :working :task {:acceptance "Retained work"}})
        (write! home (str (id 1) "/worker-result.edn") "invalid raw provider state")
        (write! home (str (id 1) "/checks/log.txt") "private raw log")
        (write! home "current.edn" "not history input")
        (let [before (snapshot root)]
          (with-redefs [agent/start! forbidden work/run! forbidden work/decide! forbidden storage/save! forbidden
                        ;; Discovery must use only its no-follow work.edn reader.
                        clojure.core/slurp forbidden]
            (is (= :interrupted (:status (first (rows home nil)))))
            (is (= {:rows []} (history/recent (str missing) nil)))
            (is (= {:rows []} (history/recent (str home) (id 1)))))
          (is (= before (snapshot root)))
          (is (not (.exists missing))))))))

(deftest unreadable-home-and-oversized-or-deeply-malformed-records-stay-bounded
  (fixture
    (fn [root]
      (let [home (io/file root "home") file-home (write! root "file-home" "not a directory")]
        (write! home (str (id 1) "/work.edn") (apply str (repeat (inc (* 1024 1024)) "x")))
        (write! home (str (id 2) "/work.edn") (apply str (repeat 10000 "[")))
        (is (= [:unavailable :unavailable] (mapv :status (rows home nil))))
        (is (= [] (:rows (history/recent (str file-home) nil))))
        (is (string? (:error (history/recent (str file-home) nil))))))))

(deftest a-prior-outcome-remains-visible-after-current-identity-changes
  (fixture
    (fn [root]
      (let [home (io/file root "home")]
        (record! home 1 {:status :accepted :created-at "2026-10-01T00:00:00Z"})
        (write! home "current.edn" (pr-str {:id (id 1) :title "Previous task"}))
        (let [rt (runtime/runtime {:repository (str (io/file root "repo")) :home (str home)})]
          (is (= [] (get-in @(:state rt) [:recent-work :rows])))
          (reset! (:record rt) {:id (id 2) :title "New task" :work {:status :admitted}})
          (let [state (#'runtime/projection rt)]
            (is (= :admitted (get-in state [:current :status])))
            (is (= [(id 1)] (mapv :id (get-in state [:recent-work :rows]))))
            (is (= :accepted (get-in state [:recent-work :rows 0 :status])))))))))
