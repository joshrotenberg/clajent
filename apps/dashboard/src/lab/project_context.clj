(ns lab.project-context
  "A deterministic, byte-bounded PROJECT CONTEXT view of one project snapshot.
  Pure: it reads values and never changes state. The budget covers this view only,
  not the instructions, task or worker results a final prompt adds around it."
  (:import (java.nio.charset StandardCharsets)))

(def default-max-bytes 20480)
(def default-max-notes 12)
(def active-rank {:working 0 :blocked 1 :ready 2})
(def counted-statuses #{:ready :working :blocked :done})

(defn serialize
  "pr-str with fixed printer settings, so ambient print limits never change the view or its size."
  [x]
  (binding [*print-length* nil *print-level* nil *print-meta* false *print-dup* false
            *print-readably* true *print-namespace-maps* false]
    (pr-str x)))
(defn byte-size [x] (alength (.getBytes ^String (serialize x) StandardCharsets/UTF_8)))

(defn- measured
  "Stores the exact UTF-8 size of the serialized view, including the size field itself."
  [v]
  (let [base-size (byte-size (assoc-in v [:context-budget :bytes] 0))]
    ;; Only the decimal digit count of :bytes changes. Serialize once, then solve
    ;; that small arithmetic fixed point instead of printing every task repeatedly.
    (loop [guess base-size]
      (let [size (+ base-size (dec (count (str guess))))]
        (if (= size guess)
          (assoc-in v [:context-budget :bytes] size)
          (recur size))))))

(defn- task-order
  "Backlog indexes by priority: working, blocked, ready (backlog order), then done
  (most recently reviewed first), then any other status (backlog order)."
  [p]
  (let [updated (into {} (map (juxt :id :updated-order) (:items p)))
        indexed (map-indexed vector (:backlog p))
        tier (fn [pred key-fn] (map first (sort-by key-fn (filter (comp pred :status second) indexed))))]
    (concat (tier active-rank (fn [[i t]] [(active-rank (:status t)) i]))
            (tier #{:done} (fn [[i t]] [(- (or (updated (:id t)) 0)) (- i)]))
            (tier #(not (or (active-rank %) (= :done %))) first))))

(defn- status-key [t] (if (counted-statuses (:status t)) (:status t) :other))

(defn- inventory [p]
  (let [refs (keep-indexed (fn [n i]
                             (when (:artifact-path i)
                               [n {:task-id (:id i) :path (:artifact-path i)
                                   :review-status (:review-status i)}])) (:items p))]
    {:task-counts (frequencies (map status-key (:backlog p)))
     :ref-count (count refs) :refs-by-task (group-by #(get-in % [1 :task-id]) refs)}))

(defn- build [p notes implementation max-bytes inventory {:keys [tasks summary? note-idx]}]
  ;; Work per candidate depends on the small selected view, not a fresh scan of
  ;; every source task. This matters when oversized candidates are skipped.
  (let [kept (mapv #(nth (:backlog p) %) (sort tasks))
        ids (set (map :id kept))
        kept-refs (->> ids (mapcat (:refs-by-task inventory)) (sort-by first) (mapv second))
        kept-notes (mapv #(nth notes %) (sort note-idx))
        selected-counts (frequencies (map status-key kept))
        omitted {:tasks (into (sorted-map)
                              (keep (fn [[status n]]
                                      (let [remaining (- n (get selected-counts status 0))]
                                        (when (pos? remaining) [status remaining]))))
                              (:task-counts inventory))
                 :artifact-refs (- (:ref-count inventory) (count kept-refs))
                 :notes (- (count notes) (count kept-notes))
                 :prior-summary (if (and (get-in p [:lead :last-summary]) (not summary?)) 1 0)}]
    {:brief (:brief p)
     :implementation implementation
     :backlog kept
     :artifacts kept-refs
     :prior-summary (when summary? (get-in p [:lead :last-summary]))
     :project-notes kept-notes
     :context-budget {:scope "PROJECT CONTEXT only. Prompt instructions, the assigned task and worker results are outside this budget."
                      :max-bytes max-bytes :bytes 0
                      :complete? (and (empty? (:tasks omitted)) (every? zero? (vals (dissoc omitted :tasks))))
                      :omitted omitted
                      :source (str "Omitted material remains in authoritative state for project " (pr-str (:id p))
                                   " (:backlog, :items, user notes in :messages). It is not shown here.")}}))

(defn view
  "Brief and implementation are mandatory and never clipped; throws ex-info when they
  cannot fit. Optional material is added whole, in priority order; a candidate
  that does not fit is omitted without preventing later smaller candidates.
  notes are all user note texts, oldest first; only the last max-notes are candidates."
  ([p notes implementation] (view p notes implementation {}))
  ([p notes implementation {:keys [max-bytes max-notes] :or {max-bytes default-max-bytes max-notes default-max-notes}}]
   (when-not (and (integer? max-bytes) (pos? max-bytes)
                  (integer? max-notes) (<= 0 max-notes))
     (throw (ex-info "Context budgets require positive integer bytes and nonnegative integer notes."
                     {:reason :invalid-context-budget})))
   (let [notes (vec notes)
         p (update p :backlog vec)
         inventory (inventory p)
         fit (fn [sel] (let [v (measured (build p notes implementation max-bytes inventory sel))]
                         (when (<= (get-in v [:context-budget :bytes]) max-bytes) v)))
         base {:tasks #{} :summary? false :note-idx #{}}
         steps (concat (map (fn [i] #(update % :tasks conj i)) (task-order p))
                       (when (get-in p [:lead :last-summary]) [#(assoc % :summary? true)])
                       (map (fn [i] #(update % :note-idx conj i))
                            (take max-notes (reverse (range (count notes))))))]
     (if-let [v (fit base)]
       (loop [v v sel base [step & more] steps]
         (if step
           (if-let [next-v (fit (step sel))]
             (recur next-v (step sel) more)
             (recur v sel more))
           v))
       (let [size (get-in (measured (build p notes implementation max-bytes inventory base)) [:context-budget :bytes])]
         (throw (ex-info (str "Mandatory project context (brief and implementation) needs " size
                              " bytes, over the " max-bytes " byte PROJECT CONTEXT budget. No model call started.")
                         {:reason :mandatory-context-over-budget :bytes size :max-bytes max-bytes})))))))

(defn completeness [v]
  (if (get-in v [:context-budget :complete?])
    "PROJECT below is the complete project context for this wake. "
    "PROJECT below is a bounded, partial view: :context-budget counts omitted tasks, notes and artifact references. Omitted material exists but is not shown; do not assume it is absent. "))
