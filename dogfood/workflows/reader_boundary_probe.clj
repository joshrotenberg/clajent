(ns dogfood.reader-boundary-probe
  "Round-two fixtures. Loading is passive; no provider or filesystem discovery."
  (:require [clajent.skills :as skills] [clajent.schedule :as schedule] [clajent.run :as run]
            [clajent.skills-test :as sample] [clajent.schedule-recovery-test :as recovery]
            [clojure.edn :as edn] [clojure.java.io :as io]))

(defn fail! [ok message] (when-not ok (throw (ex-info message {}))))
(defn admission [text]
  (let [file (java.io.File/createTempFile "clajent-reader-boundary-" ".edn") reads (atom 0)]
    (try
      (spit file text :encoding "UTF-8")
      (let [error (with-redefs [edn/read (fn [& _] (swap! reads inc)
                                         (throw (ex-info "Reader admission sentinel" {:kind :reader-admitted})))]
                    (try (skills/read-file (.getCanonicalPath file)) nil
                         (catch Throwable e (ex-data e))))]
        {:reader-admissions @reads :kind (:kind error)})
      (finally (.delete file)))))
(defn reader! [output]
  (let [deep (str (apply str (repeat 5000 "[")) "0" (apply str (repeat 5000 "]")))
        rows (mapv (fn [[name text expected]]
                     (assoc (admission text) :case name :expected expected))
                   [[:lf-depth (str ";comment\n" deep) :skill-depth-limit]
                    [:cr-depth (str ";comment\r" deep) :skill-depth-limit]
                    [:crlf-depth (str ";comment\r\n" deep) :skill-depth-limit]
                    [:cr-metadata ";comment\r^:x {}" :unsupported-skill-edn]
                    [:namespace-prefix-chain (str (apply str (repeat 5000 "#: ")) "scope {}") :unsupported-skill-edn]])
        positives (mapv (fn [terminator]
                          (let [file (java.io.File/createTempFile "clajent-valid-skill-" ".edn")]
                            (try
                              (spit file (str "; comment" terminator (pr-str (sample/definition))) :encoding "UTF-8")
                              (= (sample/definition) (:definition (skills/read-file (.getCanonicalPath file))))
                              (finally (.delete file))))) ["\n" "\r" "\r\n"])
        result {:runtime (if (System/getProperty "babashka.version") :bb :jvm)
                :rows rows :valid-lf-cr-crlf positives}]
    (spit output (str (pr-str result) "\n"))
    (prn result)
    (fail! (every? true? positives) "A valid comment spelling was rejected")
    (fail! (every? #(and (zero? (:reader-admissions %)) (= (:expected %) (:kind %))) rows)
           "Preflight admitted forbidden reader work")))
(defn error-kind [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:kind (ex-data e)))))
(defn schedule! [output]
  (let [starts (atom 0) calls (atom 0)
        owner (with-redefs [run/start! (fn [& _] (swap! starts inc) (throw (ex-info "Unexpected restore launch" {})))]
                (schedule/restore (recovery/doc (recovery/active))
                                  {:clock (constantly 20) :handlers {:work (fn [_ _] (swap! calls inc))}}))]
    (try
      (with-redefs [run/start! (fn [& _] (swap! starts inc) (throw (ex-info "Unexpected launch" {})))]
        (fail! (= :invalid-input (error-kind #(schedule/resume! owner :job))) "Missing policy accepted")
        (fail! (= :invalid-input (error-kind #(schedule/resume! owner :job {:missed :coalesce}))) "Missing acknowledgement accepted")
        (schedule/resume! owner :job {:missed :coalesce :acknowledge-unknown? true})
        (schedule/pause! owner :job)
        (fail! (= :invalid-input (error-kind #(schedule/resume! owner :job))) "Pause cleared policy requirement")
        (fail! (= :invalid-input (error-kind #(schedule/resume! owner :job {:missed :coalesce}))) "Pause cleared unknown acknowledgement")
        (schedule/resume! owner :job {:missed :coalesce :acknowledge-unknown? true})
        (fail! (and (zero? @starts) (zero? @calls)) "Admission launched work"))
      (schedule/tick! owner)
      (let [handle (schedule/run-handle owner :job) terminal (deref handle 5000 ::pending)]
        (fail! (= :completed (:status terminal)) "Owned run did not finish"))
      (schedule/pause! owner :job)
      (fail! (:enabled? (schedule/resume! owner :job)) "New owned launch did not supersede recovery flags")
      (let [result {:runtime (if (System/getProperty "babashka.version") :bb :jvm)
                    :policy-and-ack-persist-before-launch true :zero-prelaunch-starts @starts
                    :owned-handler-calls @calls :new-owned-launch-supersedes-flags true}]
        (spit output (str (pr-str result) "\n")) (prn result))
      (finally (schedule/close! owner)))))
(defn guidance! [output]
  (let [loaded (skills/read-file (.getCanonicalPath (io/file "dogfood/skills/clajent/schedule.edn")))
        old (skills/read-file (.getCanonicalPath (io/file "dogfood/skills/versions/clajent/schedule/3.edn")))
        selected (skills/select [(:definition loaded)] {:namespaces ['clajent.schedule]})
        rendered (skills/render selected {:max-chars 16000})
        result {:runtime (if (System/getProperty "babashka.version") :bb :jvm)
                :selected-version (get-in loaded [:definition :version])
                :raw-sha256 (:sha256 loaded) :archived-v3-sha256 (:sha256 old)
                :canonical-pins (:pins selected) :rendered-sha256 (:sha256 rendered) :rendered-chars (:chars rendered)}]
    (fail! (= 4 (:selected-version result)) "Wrong schedule guidance version")
    (fail! (= "cb5cced324582fcaa4be302f738ce7039fffed70b9d1926b3a13eb627c49b2d9" (:sha256 old)) "Prior v3 changed")
    (fail! (:complete? rendered) "Guidance was clipped")
    (spit output (str (pr-str result) "\n")) (prn result)))
(defn catalog! [output]
  (let [plan (edn/read-string (slurp "dogfood/plans/reader-boundary.edn"))
        rows (mapv (fn [path]
                     (let [bytes (java.nio.file.Files/readAllBytes (.toPath (io/file path)))
                           digest (.digest (java.security.MessageDigest/getInstance "SHA-256") bytes)
                           hash (apply str (map #(format "%02x" (bit-and 255 %)) digest))]
                       (merge {:path path :raw-sha256 hash :bytes (alength bytes)}
                              (try
                                (let [read (skills/read-file (.getCanonicalPath (io/file path)) {:legacy-operations? true})
                                      selected (skills/select [(:definition read)] {:namespaces [(get-in read [:definition :namespace])]})]
                                  {:accepted? true :definition (:definition read) :pins (:pins selected)})
                                (catch clojure.lang.ExceptionInfo e {:accepted? false :error (ex-data e)})))))
                   (:catalog-paths plan))
        result {:runtime (if (System/getProperty "babashka.version") :bb :jvm) :rows rows}]
    (fail! (seq rows) "Explicit catalog list is empty")
    (spit output (str (pr-str result) "\n"))
    (prn {:catalog-files (count rows) :accepted (count (filter :accepted? rows))
          :rejected (count (remove :accepted? rows))})))
(defn -main [mode output]
  (case mode "reader" (reader! output) "schedule" (schedule! output) "guidance" (guidance! output) "catalog" (catalog! output)))
