(ns clajent.protocol.model
  "The session view as a fold over kernel events.

   The kernel and every client apply the same function to the same events, so
   a client that has seen events up to :seq N holds exactly the kernel's view
   at N. Plain cljc: the ClojureScript client can share it."
  (:require
   [clojure.string :as str]))

(def log-limit 200)

(defonce ^{:private true :doc "Extension reducers by event namespace."} reducers (atom {}))

(defn register-reducer!
  "Fold an extension's events into the view: (f view event) -> view for every
   event in namespace `ns-name`. Register it from a cljc namespace that both
   the kernel and clients load, so replicas stay equal to the kernel's view."
  [ns-name f]
  (swap! reducers assoc (name ns-name) f))

(defn- log [session ts text]
  (update session :log (fn [l] (let [l (conj (or l []) {:ts ts :text text})]
                                 (if (> (count l) log-limit) (subvec l (- (count l) log-limit)) l)))))

(defn- touch [session ts] (assoc session :updated ts))

(defn- clip [s n] (let [s (str s)] (if (> (count s) n) (str (subs s 0 (dec n)) "…") s)))

(defn- drop-echo
  "The final assistant message arrives as activity and again as the answer;
   keep only the answer."
  [session answer]
  (let [l (:log session) t (:text (peek l))]
    (if (and (string? t) (string? answer) (str/starts-with? t "· ")
             (str/starts-with? (str/trim answer) (str/replace (subs t 2) #"…$" "")))
      (assoc session :log (pop l))
      session)))

(def terminal #{:failed :closed :detached})

(defn- settle
  "Status from what is still in flight. A session that has failed, closed or
   been detached stays that way when its last turn reports in."
  [s]
  (if (terminal (:status s))
    s
    (assoc s :status (cond (seq (:pending s)) :waiting (seq (:active s)) :running :else :idle))))

(defn apply-event
  "Fold one event into the view. Unknown events leave it unchanged."
  [view {:keys [event ts] :as e}]
  (let [id (:session/id e)
        upd (fn [f & args] (if (get-in view [:sessions id])
                             (apply update-in view [:sessions id] (comp #(touch % ts) f) args)
                             view))]
    (case event
      (:kernel/snapshot :kernel/checkpoint) (:view e)
      :session/created (assoc-in view [:sessions id]
                                 (-> (:session e) (assoc :id id :status :opening :created ts :turns 0)
                                     (touch ts) (log ts (str "created (" (name (get-in e [:session :provider])) ")"))))
      :session/opened (upd #(-> % (assoc :status :idle :options (:options e)) (log ts "connection open")))
      :session/reattached (upd #(-> % (assoc :status :idle) (log ts "reattached to provider session")))
      :session/turn-started (upd #(-> % (assoc :status :running :last-prompt (:prompt e))
                                      (update :turns inc)
                                      (update :active (fnil conj []) (:turn/id e))
                                      (log ts (str "› " (clip (:prompt e) 120)))))
      :session/activity (upd #(log % ts (:text e)))
      :session/identified (upd #(assoc % :provider-session-id (:provider-session-id e)))
      :session/approval-requested
      (upd #(-> % (assoc :status :waiting)
                (assoc-in [:pending (:request-id e)] (select-keys e [:request-id :turn/id :tool :detail]))
                (log ts (str "? " (:tool e) " " (clip (:detail e) 100)))))
      :session/approval-decided
      (upd #(let [s (update % :pending dissoc (:request-id e))]
              (-> s settle
                  (log ts (str (if (= :allow (:decision e)) "✓ allowed " "✗ denied ")
                               (:tool e) (when-let [by (:by e)] (str " by " by)))))))
      :session/turn-completed (let [{:keys [status answer error]} (:result e)]
                                (upd #(-> % (assoc :last-result status)
                                          (update :active (fn [a] (vec (remove #{(:turn/id e)} a))))
                                          (update :pending (fn [p] (into {} (remove (fn [[_ r]] (= (:turn/id e) (:turn/id r)))) p)))
                                          settle
                                          (cond-> (= :completed status) (drop-echo answer))
                                          (log ts (if (= :completed status)
                                                    (str "◇ " (clip answer 160))
                                                    (str "✗ turn " (name status) (when error (str ": " (clip error 100)))))))))
      :session/interrupt-requested (upd #(log % ts (if (= :timeout (:reason e)) "turn timed out; interrupting" "interrupt requested")))
      :session/rejected view
      :session/failed (upd #(-> % (assoc :status :failed :error (:error e)) (log ts (str "✗ " (:error e)))))
      :session/closed (upd #(-> % (assoc :status :closed) (log ts "closed")))
      :session/detached (upd #(-> % (assoc :status :detached) (dissoc :active :pending)
                                   (log ts "kernel restarted; process gone")))
      (if-let [f (some->> event namespace (get @reducers))]
        (f view e)
        view))))

(defn open? [s] (#{:opening :idle :running :waiting} (:status s)))
