(ns clajent.kernel.events
  "The kernel event stream.

   publish! stamps each event with a monotonic :seq and :ts, folds it into the
   view, appends durable events to the journal and offers it to every
   subscriber, all under one lock so seq order, view and delivery agree.

   Subscriber queues are bounded and offered without blocking. A full queue
   marks its subscription lagged and stops receiving offers; once the reader
   drains it, take! refills it from the buffer after the last delivered event,
   so a slow reader sees a gap-free stream. Only when the buffer no longer
   holds those events does the reader get a :kernel/snapshot marked :lost."
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clajent.protocol.model :as model])
  (:import
   (java.util.concurrent LinkedBlockingQueue TimeUnit)))

(def buffer-limit 4096)
(def queue-limit 1024)
(def frame-limit
  "Events larger than this (as EDN) keep their envelope and lose their :frame."
  (* 256 1024))

(def transient-events
  "Kept in the buffer and streamed, never journaled: native frames are large
   and the CLIs persist their own transcripts."
  #{:session/native})

(def ^:private initial {:seq 0 :view {:sessions {}} :buffer [] :subs {} :journal nil})

(defonce ^:private lock (Object.))
(defonce ^:private state (atom initial))

(defonce ^{:doc "When set, a fn called with each event before it is stamped,
  e.g. a contract check in tests. It must not publish."}
  check-hook (atom nil))

(defn reset-state!
  "Forget every event, subscriber and journal. For tests."
  []
  (locking lock (reset! state initial)))

(defn current-seq [] (:seq @state))
(defn view [] (:view @state))
(defn snapshot [] (locking lock {:seq (:seq @state) :view (:view @state)}))

(defn- journal! [e]
  (when-let [path (:journal @state)]
    (when-not (transient-events (:event e))
      (spit path (str (pr-str e) "\n") :append true))))

(defn- bound-frame [e]
  (if (contains? e :frame)
    (let [n (count (pr-str (:frame e)))]
      (if (> n frame-limit)
        (assoc e :frame nil :omitted {:bytes n :reason :frame-limit})
        e))
    e))

(defn- queue [n] (LinkedBlockingQueue. (int (max queue-limit (+ n queue-limit)))))

(defn publish!
  "Publish an event map with an :event keyword. Returns the stamped event."
  [e]
  (let [e (bound-frame e)]
    (when-let [check @check-hook] (check e))
    (locking lock
      (let [{:keys [seq subs]} @state
            e (assoc e :seq (inc seq) :ts (System/currentTimeMillis))]
        (swap! state (fn [s] (-> s
                                 (assoc :seq (:seq e))
                                 (update :view model/apply-event e)
                                 (update :buffer #(let [b (conj % e)]
                                                    (if (> (count b) buffer-limit) (subvec b (- (count b) buffer-limit)) b))))))
        (journal! e)
        (doseq [[_ {:keys [lagged] :as sub}] subs
                :when (nil? @lagged)]
          (when-not (.offer ^LinkedBlockingQueue @(:queue sub) e)
            (reset! lagged (:seq e))))
        e))))

(defn- fill!
  "Point a subscription's queue at everything after `since`: the buffered
   events if they are all still there, else a snapshot marked :lost."
  [sub since]
  (let [{:keys [seq buffer view]} @state
        oldest (or (:seq (first buffer)) (inc seq))
        resumable? (and since (<= (dec oldest) since seq))
        missed (when resumable? (filterv #(> (:seq %) since) buffer))
        q (queue (count missed))]
    (if resumable?
      (doseq [e missed] (.offer q e))
      (.offer q (cond-> {:event :kernel/snapshot :seq seq :view view}
                  since (assoc :lost {:after since :oldest-buffered oldest}))))
    (reset! (:queue sub) q)
    (reset! (:lagged sub) nil)
    resumable?))

(defn subscribe!
  "Register a subscriber. With :since N it starts with the events after N, or
   a :lost snapshot if they are gone; without, with a snapshot. Nothing
   published afterwards is missed."
  [id & {:keys [since]}]
  (locking lock
    (let [sub {:id id :queue (atom nil) :lagged (atom nil)}
          resumed? (fill! sub since)]
      (swap! state assoc-in [:subs id] sub)
      {:sub sub :resumed? (boolean resumed?) :seq (:seq @state)})))

(defn unsubscribe! [id] (swap! state update :subs dissoc id))

(defn take!
  "Next event for a subscription, or nil after `timeout-ms`. Resumes a lagged
   subscription from the buffer once its queue is drained."
  [{:keys [sub]} timeout-ms]
  (or (.poll ^LinkedBlockingQueue @(:queue sub) timeout-ms TimeUnit/MILLISECONDS)
      (when @(:lagged sub)
        (locking lock
          (when-let [first-missed @(:lagged sub)]
            (when (.isEmpty ^LinkedBlockingQueue @(:queue sub))
              (fill! sub (dec first-missed)))))
        (.poll ^LinkedBlockingQueue @(:queue sub) 0 TimeUnit/MILLISECONDS))))

(defn read-page
  "Up to `limit` buffered events after `since`, without subscribing."
  [since limit]
  (let [{:keys [seq buffer]} @state
        oldest (or (:seq (first buffer)) (inc seq))
        since (or since 0)
        page (into [] (comp (filter #(> (:seq %) since)) (take limit)) buffer)]
    {:events page
     :seq (or (:seq (peek page)) since)
     :latest-seq seq
     :has-more (< (or (:seq (peek page)) since) seq)
     :lost (when (< since (dec oldest)) {:after since :oldest-buffered oldest})}))

(def compact-threshold
  "A journal longer than this many events is compacted at startup."
  10000)

(defn compact!
  "Replace the journal with one :kernel/checkpoint holding the current view
   and seq. Replay then starts from the checkpoint. Buffered events and live
   subscribers are not affected. Returns the number of lines replaced."
  []
  (locking lock
    (when-let [path (:journal @state)]
      (let [f (io/file path)
            before (if (.exists f) (with-open [r (io/reader f)] (count (line-seq r))) 0)
            tmp (io/file (str path ".compacting"))
            {:keys [seq view]} @state]
        (spit tmp (str (pr-str {:event :kernel/checkpoint :seq seq :ts (System/currentTimeMillis) :view view}) "\n"))
        (.renameTo tmp f)
        before))))

(defn refold!
  "Recompute the view from the journal (or, without one, the buffer), keeping
   seq and buffer. Run after extensions register their reducers, so state from
   earlier runs is folded through them too."
  []
  (locking lock
    (let [{:keys [journal buffer]} @state
          evs (if (and journal (.exists (io/file journal)))
                (with-open [r (io/reader journal)]
                  (into [] (keep #(try (edn/read-string %) (catch Exception _ nil))) (line-seq r)))
                buffer)]
      (swap! state assoc :view (reduce model/apply-event {:sessions {}} evs)))))

(defn recover!
  "Replay a journal into the view and seq, then journal new events to it.
   With no path the kernel keeps no journal: an ad hoc kernel in a script."
  [path]
  (when path (io/make-parents path))
  (let [events (when (and path (.exists (io/file path)))
                 (with-open [r (io/reader path)]
                   (into [] (keep #(try (edn/read-string %) (catch Exception _ nil))) (line-seq r))))]
    (locking lock
      (swap! state assoc
             :journal path
             :seq (or (:seq (peek events)) 0)
             :view (reduce model/apply-event {:sessions {}} events)
             :buffer (vec (take-last buffer-limit events))))
    (count events)))
