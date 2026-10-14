(ns clajent.internal.history-metadata
  "Explicit-file stat reader; no traversal, transcript bytes or live adoption."
  (:require [clajent.internal.history-request :as request]
            [clajent.internal.history-data :as report]
            [clajent.internal.session-data :as data])
  (:import (java.io File IOException)
           (java.nio.file Files LinkOption)
           (java.nio.file.attribute BasicFileAttributes)))

(defn- read-attributes [path]
  (Files/readAttributes (.toPath (File. ^String path)) BasicFileAttributes
                       (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])))

(defn- io-reason [class-names]
  (cond
    (some #{"java.io.InterruptedIOException" "java.nio.channels.ClosedByInterruptException"} class-names) :interrupted
    (some #{"java.nio.file.NoSuchFileException"} class-names) :missing
    (some #{"java.nio.file.AccessDeniedException"} class-names) :denied
    :else :io-error))

(defn- exception-classes [exception]
  ;; Some NIO subclasses are not directly importable in Babashka's native image.
  ;; Match actual class ancestry, never error-message text.
  (loop [type (class exception) names []]
    (if type
      (recur (.getSuperclass ^Class type) (conj names (.getName ^Class type)))
      names)))

(defn- outcome [path]
  (try
    (let [^BasicFileAttributes attributes (read-attributes path)]
      (cond
        (.isSymbolicLink attributes) {:status :failed :reason :symlink}
        (not (.isRegularFile attributes)) {:status :failed :reason :nonregular}
        :else {:status :inspected :size-bytes (.size attributes)
               :modified-ms (.toMillis (.lastModifiedTime attributes))}))
    (catch InterruptedException _
      (.interrupt (Thread/currentThread)) {:status :failed :reason :interrupted})
    (catch SecurityException _ {:status :failed :reason :denied})
    (catch IllegalArgumentException e
      (if (some #{"java.nio.file.InvalidPathException"} (exception-classes e))
        {:status :failed :reason :invalid-path}
        (throw e)))
    (catch IOException e
      (let [reason (io-reason (exception-classes e))]
        (when (= :interrupted reason) (.interrupt (Thread/currentThread)))
        {:status :failed :reason reason}))))

(defn- result-problem [value]
  (cond
    (not (data/plain-map? value)) {:path [] :reason :not-a-map}
    (not (#{:returned :stopped} (:status value))) {:path [:status] :reason :invalid-value}
    (not (every? (if (= :stopped (:status value)) #{:status :method :report :reason}
                    #{:status :method :report}) (keys value))) {:path [] :reason :unsupported-field}
    (not= :basic-attributes-no-follow-leaf (:method value)) {:path [:method] :reason :invalid-value}
    (not (contains? value :report)) {:path [:report] :reason :missing-value}
    :else
    (or (when-let [p (first (:problems (report/check (:report value))))]
          (update p :path #(into [:report] %)))
        (case (:status value)
          :returned (when (or (not (true? (get-in value [:report :coverage :attempts-complete?])))
                              (some #(= :interrupted (get-in % [:file :reason]))
                                    (get-in value [:report :entries])))
                      {:path [:report :coverage] :reason :inconsistent-coverage})
          :stopped (when-not (and (= :caller-interrupted (:reason value))
                                   (some #(or (= :not-inspected (get-in % [:file :status]))
                                              (= :interrupted (get-in % [:file :reason])))
                                         (get-in value [:report :entries])))
                     {:path [:reason] :reason :inconsistent-stop})))))

(def contract {:schema [:fn #(nil? (result-problem %))] :problem result-problem})
(def schema (:schema contract))
(def check (data/checker contract))
(defn validate!
  "Validate only reader result shape/consistency, not filesystem freshness or origin."
  [value]
  (when-let [p (result-problem value)]
    (throw (ex-info "Invalid historical metadata reader result" (assoc p :kind :contract))))
  value)

(defn- result [intent outcomes stopped?]
  (validate!
   (cond-> {:status (if stopped? :stopped :returned)
            :method :basic-attributes-no-follow-leaf :report (report/report intent outcomes)}
     stopped? (assoc :reason :caller-interrupted))))

(defn inspect!
  "Validate all intent before stat; one basic-attributes attempt per supplied path.
  No transcript bytes, home/config lookup, traversal, canonicalization, worker or retry.
  Paths/order/duplicates stay exact in reports; parent symlinks can resolve on the host.
  Expected I/O and NIO path-interpretation failures remain entries. Caller interruption
  stops additional calls, preserving the flag/unattempted entries, not cancelling CLI work.
  No hard elapsed-time bound/prompt cancellation/atomic snapshot/durable availability.
  Unexpected exceptions stop with bounded counts/effects-unknown diagnostics, no raw data."
  [intent]
  (request/validate! intent)
  (let [paths (:files intent)]
    (loop [i 0 outcomes []]
      (cond
        (= i (count paths)) (result intent outcomes false)
        (.isInterrupted (Thread/currentThread))
        (result intent (into outcomes (repeat (- (count paths) i)
                                             {:status :not-inspected :reason :not-attempted})) true)
        :else
        (let [file (try (outcome (nth paths i))
                        (catch Exception _
                          (throw (ex-info "Historical metadata inspection failed"
                                          {:kind :history-inspection :reason :unexpected-filesystem-error
                                           :path [:files i] :files-attempted (inc i)
                                           :inspection-effects :unknown}))))]
          (if (= :interrupted (:reason file))
            (result intent (into (conj outcomes file)
                                 (repeat (- (count paths) (inc i))
                                         {:status :not-inspected :reason :not-attempted})) true)
            (recur (inc i) (conj outcomes file))))))))
