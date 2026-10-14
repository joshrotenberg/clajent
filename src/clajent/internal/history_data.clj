(ns clajent.internal.history-data
  "Pure supplied metadata report contract; not a reader or native identity proof."
  (:require [clajent.internal.history-request :as request]
            [clajent.internal.session-data :as data]))

(def failure-reasons #{:missing :denied :symlink :nonregular :io-error :interrupted :invalid-path})
(defn- signed64? [x] (and (integer? x) (<= Long/MIN_VALUE x Long/MAX_VALUE)))
(defn- size? [x] (and (signed64? x) (<= 0 x)))
(defn- counter? [x] (and (integer? x) (<= 0 x request/max-files)))

(defn- closed-problem [value fields]
  (cond
    (not (data/plain-map? value)) {:path [] :reason :not-a-map}
    (not (every? (set (map first fields)) (keys value))) {:path [] :reason :unsupported-field}
    :else (some (fn [[key pred]]
                  (cond
                    (not (contains? value key)) {:path [key] :reason :missing-value}
                    (not (pred (get value key))) {:path [key] :reason :invalid-value})) fields)))

(defn- file-problem [value]
  (if-not (data/plain-map? value)
    {:path [] :reason :not-a-map}
    (case (:status value)
      :inspected (closed-problem value [[:status #{:inspected}] [:size-bytes size?] [:modified-ms signed64?]])
      :failed (closed-problem value [[:status #{:failed}] [:reason failure-reasons]])
      :not-inspected (closed-problem value [[:status #{:not-inspected}] [:reason #{:not-attempted}]])
      {:path [:status] :reason :invalid-value})))

(defn- prefix [path problem]
  (when problem (update problem :path #(into path %))))

(defn- entry-problem [value]
  (or (closed-problem value [[:source data/plain-map?] [:identity data/plain-map?] [:file data/plain-map?]])
      (prefix [:source] (closed-problem (:source value)
                                       [[:kind #{:claude-project-jsonl :codex-rollout-jsonl}]
                                        [:path request/file-path?]]))
      (prefix [:file] (file-problem (:file value)))))

(defn- coverage [entries]
  (let [requested (count entries)
        attempted (count (remove #(= :not-inspected (get-in % [:file :status])) entries))
        inspected (count (filter #(= :inspected (get-in % [:file :status])) entries))]
    {:scope :supplied-files :files-requested requested :files-attempted attempted
     :files-inspected inspected :attempts-complete? (= requested attempted)
     :complete? (= requested inspected)}))

(defn- problem [report]
  (or
   (closed-problem report [[:status #{:metadata-only}] [:provider #{:claude :codex}]
                          [:mode #{:filename-and-stat}] [:evidence #{:supplied-outcomes}]
                          [:entries #(and (vector? %) (<= (count %) request/max-files))]
                          [:coverage data/plain-map?]])
   (some (fn [[i entry]] (prefix [:entries i] (entry-problem entry)))
         (map-indexed vector (:entries report)))
   (prefix [:coverage]
           (closed-problem (:coverage report)
                           [[:scope #{:supplied-files}] [:files-requested counter?]
                            [:files-attempted counter?] [:files-inspected counter?]
                            [:attempts-complete? boolean?] [:complete? boolean?]]))
   ;; Reuse the filename authority; no header or filesystem confirmation is added.
   (let [entries (:entries report)
         planned (:entries (request/plan {:provider (:provider report) :mode (:mode report)
                                          :files (mapv #(get-in % [:source :path]) entries)
                                          :limits {:max-files (max 1 (count entries))}}))]
     (some (fn [[i entry expected]]
             (cond
               (not= (:source entry) (:source expected)) {:path [:entries i :source] :reason :inconsistent-source}
               (not= (:identity entry) (:identity expected)) {:path [:entries i :identity] :reason :inconsistent-identity}))
           (map vector (range) entries planned)))
   (when (not= (:coverage report) (coverage (:entries report)))
     {:path [:coverage] :reason :inconsistent-coverage})))

(def contract
  ;; One shape/consistency authority. Optional Malli wraps the same predicate;
  ;; it is deliberately opaque to JSON Schema export, not a second validator.
  {:schema [:fn #(nil? (problem %))] :problem problem})
(def schema (:schema contract))
(def check (data/checker contract))
(defn validate!
  "Return original closed report; shape validation does not verify supplied stats."
  [report]
  (when-let [p (problem report)]
    (throw (ex-info "Invalid historical metadata report" (assoc p :kind :contract))))
  report)

(defn report
  "Assemble one exact supplied outcome per requested path, with no I/O.
  An inspected outcome means the input says stats are available, not that this
  function observed a file. Counts describe supplied operations only; even an
  empty complete report is not an exhaustive search or proof of no history.
  IDs remain filename candidates. No handles, continuation, accounting or grants."
  [intent outcomes]
  (let [planned (request/plan intent)]
    (when-not (and (vector? outcomes) (= (count outcomes) (count (:entries planned))))
      (throw (ex-info "Invalid supplied historical outcomes"
                      {:kind :invalid-input :path [:outcomes] :reason :count-mismatch})))
    (when-let [p (some (fn [[i value]] (prefix [:outcomes i] (file-problem value)))
                      (map-indexed vector outcomes))]
      (throw (ex-info "Invalid supplied historical outcomes" (assoc p :kind :invalid-input))))
    (let [entries (mapv #(-> %1 (dissoc :availability) (assoc :file %2)) (:entries planned) outcomes)]
      (validate! {:status :metadata-only :provider (:provider intent) :mode (:mode intent)
                  :evidence :supplied-outcomes :entries entries :coverage (coverage entries)}))))
