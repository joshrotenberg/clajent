(ns clajent.kernel.registry
  "Extension registry. Three kinds, with different guarantees:

     :command      a new RPC op.  {:handler (fn [params ctx]) :doc :params :tui}
                   Listed by :ops/list, so clients discover it.
     :observer     sees events.   {:observe (fn [event]) :on #{event-kw ...}}
                   Runs on its own thread from its own bounded queue; it cannot
                   block or change the kernel.
     :interceptor  decides.       {:point kw :handler (fn [ctx] ctx') :order n :timeout-ms n}
                   Runs in :order at a decision point. Returns a new ctx, or
                   nil for no change; {:veto reason} stops the chain. A throw or
                   timeout is reported and skipped, so a broken interceptor
                   degrades to the default instead of failing the kernel.

   Registering an id again replaces it, which is how the REPL edits a running kernel."
  (:require
   [clajent.kernel.events :as events]))

(defonce ^:private registry (atom {}))
(defonce ^:private observer-threads (atom {}))

(defn- check! [id {:keys [kind] :as spec}]
  (let [need (case kind
               :command [:handler]
               :observer [:observe]
               :interceptor [:point :handler]
               (throw (ex-info (str "unknown extension kind " (pr-str kind)) {:id id :kind kind})))]
    (doseq [k need :when (nil? (get spec k))]
      (throw (ex-info (str id " is missing " k) {:id id :missing k})))))

(defn- stop-observer! [id]
  (when-let [stop (get @observer-threads id)]
    (reset! stop true)
    (events/unsubscribe! [:observer id])
    (swap! observer-threads dissoc id)))

(defn- start-observer! [id {:keys [on]}]
  (let [stop (atom false)
        sub (events/subscribe! [:observer id] :since (events/current-seq))]
    (swap! observer-threads assoc id stop)
    (future
      (while (not @stop)
        (when-let [e (events/take! sub 250)]
          (when (or (nil? on) (contains? on (:event e)))
            ;; looked up per event so a re-registered :observe takes effect at once
            (when-let [f (get-in @registry [id :observe])]
              (try (f e)
                   (catch Throwable t
                     (events/publish! {:event :extension/failed :extension/id id
                                       :reason :exception :message (ex-message t)}))))))))))

(defn reset-state!
  "Remove every extension and stop observer threads. For tests."
  []
  (doseq [id (keys @observer-threads)] (stop-observer! id))
  (reset! registry {}))

(defn register!
  [id spec]
  (check! id spec)
  (let [old (get @registry id)]
    (swap! registry assoc id (assoc spec :id id))
    (when (= :observer (:kind old)) (stop-observer! id))
    (when (= :observer (:kind spec)) (start-observer! id spec))
    (events/publish! {:event :registry/changed :extension/id id :kind (:kind spec)
                      :change (if old :replaced :added)})
    id))

(defn unregister! [id]
  (when-let [{:keys [kind]} (get @registry id)]
    (swap! registry dissoc id)
    (when (= :observer kind) (stop-observer! id))
    (events/publish! {:event :registry/changed :extension/id id :kind kind :change :removed})
    id))

(defn lookup [id] (get @registry id))

(defn of-kind [kind] (filter #(= kind (:kind %)) (vals @registry)))

(defn summary
  "The registry as data, without functions."
  []
  (->> (vals @registry)
       (map #(select-keys % [:id :kind :doc :point :order :on :required :params :tui]))
       (sort-by (juxt :kind :id))
       vec))

(defn intercept
  "Run the interceptors registered for `point` over ctx, in :order."
  [point ctx]
  (reduce (fn [ctx {:keys [id handler timeout-ms] :or {timeout-ms 1000}}]
            (if (:veto ctx)
              (reduced ctx)
              (let [fail! (fn [reason msg]
                            (events/publish! {:event :extension/failed :extension/id id :point point
                                              :reason reason :message msg})
                            ctx)
                    f (future (handler ctx))
                    r (try (deref f timeout-ms ::timeout)
                           (catch Exception e (or (ex-cause e) e)))]
                (cond
                  (= ::timeout r) (do (future-cancel f) (fail! :timeout (str "no answer in " timeout-ms "ms")))
                  (instance? Throwable r) (fail! :exception (ex-message r))
                  (nil? r) ctx
                  (map? r) r
                  :else (fail! :bad-return (str "returned " (type r)))))))
          ctx
          (sort-by #(:order % 100) (filter #(= point (:point %)) (of-kind :interceptor)))))
