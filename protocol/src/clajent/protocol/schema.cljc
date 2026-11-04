(ns clajent.protocol.schema
  "The event contract, as malli schemas.

   Every event the kernel publishes in the kernel's own namespaces (:kernel,
   :session, :registry, :extension) must match its schema here. Events in other
   namespaces belong to extensions and only need an :event keyword. Maps are
   open: an event may carry more keys than its schema names, but never fewer
   or different types. The test suite checks every event it causes."
  (:require
   [malli.core :as m]
   [malli.error :as me]))

(def session-id [:string {:min 1}])
(def turn-id [:string {:min 1}])
(def request-id [:or :string :int])
(def provider [:enum :claude :codex])

(def envelope
  [:map
   [:event :keyword]
   [:seq {:optional true} pos-int?]
   [:ts {:optional true} :int]])

(defn- event [& entries]
  (into [:map] entries))

(def options
  "What a session was opened with, as recorded on :session/opened."
  [:map
   [:provider provider]
   [:cwd :string]
   [:model {:optional true} :string]
   [:provider-options {:optional true} :map]])

(def events
  {:kernel/started (event [:port [:maybe :int]] [:replayed :int])
   :kernel/snapshot (event [:view :map] [:lost {:optional true} :map] [:resync {:optional true} :boolean])
   :kernel/checkpoint (event [:view :map])
   :registry/changed (event [:extension/id :keyword]
                            [:kind [:enum :command :observer :interceptor]]
                            [:change [:enum :added :replaced :removed]])
   :extension/failed (event [:extension/id :keyword]
                            [:reason [:enum :timeout :exception :bad-return]]
                            [:message [:maybe :string]]
                            [:point {:optional true} :keyword])
   :session/created (event [:session/id session-id]
                           [:session [:map [:provider provider] [:cwd :string] [:title :string]]])
   :session/opened (event [:session/id session-id] [:provider provider] [:options options])
   :session/reattached (event [:session/id session-id])
   :session/identified (event [:session/id session-id] [:provider-session-id :string])
   :session/turn-started (event [:session/id session-id] [:turn/id turn-id] [:prompt :string]
                                [:timeout-ms {:optional true} [:maybe pos-int?]])
   :session/activity (event [:session/id session-id] [:turn/id {:optional true} turn-id] [:text :string])
   :session/native (event [:session/id session-id] [:turn/id turn-id] [:provider provider]
                          [:queue [:enum :root :side]] [:frame [:maybe :map]]
                          [:omitted {:optional true} [:map [:bytes :int] [:reason :keyword]]])
   :session/approval-requested (event [:session/id session-id] [:turn/id turn-id] [:request-id request-id]
                                      [:tool [:maybe :string]] [:detail :string])
   :session/approval-decided (event [:session/id session-id] [:turn/id turn-id] [:request-id request-id]
                                    [:tool [:maybe :string]] [:decision [:enum :allow :deny]]
                                    [:by [:maybe :string]])
   :session/turn-completed (event [:session/id session-id] [:turn/id turn-id]
                                  [:provider {:optional true} provider]
                                  [:result [:map [:status :keyword] [:answer [:maybe :string]] [:error [:maybe :string]]]])
   :session/interrupt-requested (event [:session/id session-id] [:turn/id turn-id]
                                       [:reason {:optional true} [:enum :request :timeout]])
   :session/rejected (event [:request :map] [:reason :any])
   :session/failed (event [:session/id session-id] [:error :string])
   :session/closed (event [:session/id session-id])
   :session/detached (event [:session/id session-id])})

(def kernel-namespaces #{"kernel" "session" "registry" "extension"})

(defonce ^{:private true :doc "Event schemas registered by extensions."} extension-events (atom {}))

(defn register-events!
  "Add an extension's event schemas, {event-keyword map-schema}. A namespace
   with registered schemas is closed like the kernel's: an event in it without
   a schema is a violation.

   Call it from a schema namespace of the extension's own (like
   clajent.protocol.schema.tasks) that the kernel side and the tests require,
   not from the model namespace clients load, so a client never needs malli."
  [m]
  (swap! extension-events merge m))

(defn- closed-namespaces []
  (into kernel-namespaces (map namespace) (keys @extension-events)))

(defn schema-for
  "The schema an event must match, or the bare envelope for events of
   extensions that registered none. An unknown event in a closed namespace
   has no schema: that is a violation."
  [{:keys [event]}]
  (let [s (or (get events event) (get @extension-events event))]
    (cond
      s [:and envelope s]
      (and (keyword? event) (contains? (closed-namespaces) (namespace event))) nil
      :else envelope)))

(defn explain
  "nil when the event honours the contract, else a description of why not."
  [e]
  (if-let [s (schema-for e)]
    (some-> (m/explain s e) me/humanize)
    {:event [(str "no schema for kernel event " (:event e))]}))
