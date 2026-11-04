(ns clajent.kernel.sessions
  "Session lifecycle over clajent managed sessions.

   The kernel owns one clajent connection per session. Everything a client can
   know about a session reaches it as an event; the connection and turn handles
   stay in this namespace and never leave the process."
  (:require
   [clajent.session :as cs]
   [clojure.string :as str]
   [clajent.kernel.events :as events]
   [clajent.protocol.model :as model]
   [clajent.kernel.registry :as registry]))

;; id -> {:conn handle :turns [turn ...] :requests {request-id {:turn :request}}}
(defonce ^:private handles (atom {}))

(def defaults
  "Opening defaults. Claude may use read-only tools without asking and asks
   the kernel before anything else; Codex writes only inside its cwd and asks
   before running commands it does not trust."
  {:cwd (str (System/getProperty "user.home") "/Code/scratch/kernel-sandbox")
   :claude {:provider-options {:permission-prompts? true
                               :allowed-tools ["Read" "Glob" "Grep"]}}
   :codex {:provider-options {:sandbox "workspace-write" :approval-policy "untrusted"}
           :initialization {:params {"clientInfo" {"name" "agent-kernel" "version" "0.1"}}
                            :timeout-ms 20000}
           :thread-timeout-ms 20000}})

(defn session [id] (get-in (events/view) [:sessions id]))

(defn- fail!
  "Throw an error RPC reports with this :code."
  [code msg & {:as data}]
  (throw (ex-info msg (assoc data :code code))))

(defn- need-session! [id]
  (or (session id) (fail! :not-found (str "no session " id) :session/id id)))

(defn- need-conn! [id]
  (or (get-in @handles [id :conn])
      (fail! :not-live (str "session " id " has no live connection") :session/id id)))

;; ---------------------------------------------------------------------------
;; Frame projection: provider frames -> one-line activity
;; ---------------------------------------------------------------------------

(defn- one-line [s n]
  (let [s (str/trim (first (str/split-lines (str s " "))))]
    (if (> (count s) n) (str (subs s 0 (dec n)) "…") s)))

(defn- arg-summary [m]
  (some #(when-let [v (get m %)] (one-line v 80))
        ["command" "file_path" "path" "pattern" "url" "query" "description" "prompt"]))

(defn- claude-activity [{:keys [event-type native]}]
  (case event-type
    "system" (when (= "init" (get native "subtype"))
               [(str "ready, model " (get native "model"))])
    "assistant" (for [{:strs [type text name input]} (get-in native ["message" "content"])
                      :let [line (case type
                                   "text" (when-not (str/blank? text) (str "· " (one-line text 120)))
                                   "tool_use" (str name (when-let [a (arg-summary input)] (str ": " a)))
                                   nil)]
                      :when line]
                  (cond->> line (get native "parent_tool_use_id") (str "  ↳ ")))
    ;; root assistant frames (and their tool_use blocks) feed clajent's answer
    ;; evidence, not the side queue, so tool calls show up here as their results
    "user" (for [{:strs [type is_error content]} (let [c (get-in native ["message" "content"])] (when (sequential? c) c))
                 :when (= "tool_result" type)
                 :let [text (if (string? content) content (str/join " " (keep #(get % "text") content)))]]
             (str (if is_error "✗ tool error: " "← ") (one-line (str/replace text #"\s+" " ") 100)))
    nil))

(defn- codex-activity [thread-id {:keys [method params]}]
  (when (and (= "item/completed" method) (= thread-id (get params "threadId")))
    (let [{:strs [type text command changes server tool]} (get params "item")]
      (case type
        "agentMessage" [(str "· " (one-line text 120))]
        "commandExecution" [(str "exec: " (one-line (if (sequential? command) (str/join " " command) command) 80))]
        "fileChange" [(str "edit: " (str/join ", " (map #(get % "path") changes)))]
        "mcpToolCall" [(str "tool: " server "/" tool)]
        nil))))

(defn- activity [s frame]
  (case (:provider s)
    :claude (claude-activity frame)
    :codex (codex-activity (:provider-session-id s) frame)))

;; ---------------------------------------------------------------------------
;; Approvals
;; ---------------------------------------------------------------------------

(defn- describe
  "A pending clajent callback as kernel data."
  [{:keys [request-id tool-name input method command]}]
  {:request-id request-id
   :tool (or tool-name (some-> method (str/replace #"^item/|/requestApproval$" "")))
   :detail (or (some-> input arg-summary) (some-> command str)
               (when (seq input) (one-line (pr-str input) 80)) "")})

(defn- native-decision [provider decision message]
  (case [provider decision]
    [:claude :allow] {:behavior "allow"}
    [:claude :deny] {:behavior "deny" :message (or message "Denied by the agent kernel.")}
    [:codex :allow] "accept"
    [:codex :deny] "decline"))

(defn decide!
  "Answer one pending request. With :turn-id, the request must belong to that
   turn, so a reply meant for an earlier turn is refused. `by` names who
   decided (a user or an extension)."
  [id request-id decision & {:keys [message by turn-id]}]
  (let [{:keys [turn request] owner :turn-id} (get-in @handles [id :requests request-id])]
    (when-not turn
      (fail! :not-found (str "no pending request " (pr-str request-id) " on " id)
             :session/id id :request-id request-id))
    (when (and turn-id (not= turn-id owner))
      (fail! :not-found (str "request " (pr-str request-id) " belongs to turn " owner ", not " turn-id)
             :session/id id :request-id request-id :turn/id turn-id))
    (swap! handles update-in [id :requests] dissoc request-id)
    (cs/respond-callback! turn request-id (native-decision (:provider (session id)) decision message))
    (events/publish! {:event :session/approval-decided :session/id id :turn/id owner
                      :request-id request-id :tool (:tool request) :decision decision :by by})
    {:session/id id :turn/id owner :request-id request-id :decision decision}))

(defn- first-pending [id]
  (or (some-> (:pending (session id)) vals first :request-id)
      (fail! :not-found (str id " has no pending request") :session/id id)))

(defn approve!
  "Allow a request. :by names the decider for the record (default \"user\")."
  [id {:keys [request-id message by] turn-id :turn/id}]
  (decide! id (if (some? request-id) request-id (first-pending id)) :allow
           :message message :by (or by "user") :turn-id turn-id))

(defn deny!
  [id {:keys [request-id message by] turn-id :turn/id}]
  (decide! id (if (some? request-id) request-id (first-pending id)) :deny
           :message message :by (or by "user") :turn-id turn-id))

(defn- surface-requests!
  "Publish newly seen callbacks, then let :session/permission interceptors
   decide them. Undecided requests wait for approve!/deny!."
  [id turn-id turn]
  (doseq [cb (:requests (cs/pending-callbacks turn))
          :let [{:keys [request-id] :as req} (describe cb)]
          :when (not (get-in @handles [id :seen [turn-id request-id]]))]
    (swap! handles update id #(-> % (update :seen (fnil conj #{}) [turn-id request-id])
                                  (assoc-in [:requests request-id] {:turn turn :turn-id turn-id :request req})))
    (events/publish! (merge {:event :session/approval-requested :session/id id :turn/id turn-id} req))
    (let [{:keys [decision message by]} (registry/intercept :session/permission
                                                            {:session/id id :turn/id turn-id
                                                             :session (session id) :request req})]
      (when decision
        (decide! id request-id decision :message message :by (some-> by str))))))

;; ---------------------------------------------------------------------------
;; Turns
;; ---------------------------------------------------------------------------

(defn- watch-turn!
  "Publish a turn's frames (whole, as :session/native, and as one-line
   activity) and its callbacks as approval requests until its result settles.
   With timeout-ms, a turn still running at the deadline is interrupted and
   reported with status :timeout."
  [id turn-id turn timeout-ms]
  (future
    (let [publish-frames! (fn [poll queue wait-ms]
                            (loop [n 0]
                              (let [ob (poll turn wait-ms)]
                                (when (= :observed (:status ob))
                                  ;; a session no longer in the view (a reset) gets nothing more
                                  (when-let [{:keys [provider]} (session id)]
                                  (let [frame (dissoc (get-in ob [:native :frame]) :raw)]
                                    (events/publish! {:event :session/native :session/id id :turn/id turn-id
                                                      :provider provider :queue queue :frame frame})
                                    (doseq [text (activity (session id) frame)]
                                      (events/publish! {:event :session/activity :session/id id :turn/id turn-id :text text}))))
                                  (when (< n 64) (recur (inc n)))))))
          drain! (fn [wait-ms]
                   (publish-frames! cs/next-root-observation! :root wait-ms)
                   (publish-frames! cs/next-observation! :side wait-ms))]
      (try
        (loop [deadline (when timeout-ms (+ (System/currentTimeMillis) timeout-ms))
               timed-out? false]
          (drain! 100)
          (surface-requests! id turn-id turn)
          (let [r (cs/await-turn turn 1)
                expired? (and deadline (not timed-out?) (> (System/currentTimeMillis) deadline))]
            (cond
              (and (= :pending (:status r)) expired?)
              (do (try (cs/interrupt! turn) (catch Throwable _ nil))
                  (events/publish! {:event :session/interrupt-requested :session/id id :turn/id turn-id :reason :timeout})
                  (recur deadline true))
              (= :pending (:status r)) (recur deadline timed-out?)
              :else
              (do
                (drain! 0)
                (when-let [pid (and (nil? (:provider-session-id (session id)))
                                    (= :known (get-in r [:identity :observed :status]))
                                    (get-in r [:identity :observed :id]))]
                  (events/publish! {:event :session/identified :session/id id :provider-session-id pid}))
                (when-let [{:keys [provider]} (session id)]
                  (events/publish! {:event :session/turn-completed :session/id id :turn/id turn-id :provider provider
                                    :result {:status (if (and timed-out? (not= :completed (:status r))) :timeout (:status r))
                                             :answer (:answer r)
                                             :error (some-> (:error r) :reason name)}}))))))
        (catch Throwable t
          (when (session id)
            (events/publish! {:event :session/turn-completed :session/id id :turn/id turn-id
                              :result {:status :failed :answer nil :error (or (ex-message t) (str (type t)))}}))))
      (swap! handles update id (fn [h] (some-> h
                                               (update :turns #(vec (remove (fn [t] (= turn-id (:id t))) %)))
                                               (update :requests #(into {} (remove (fn [[_ v]] (= turn-id (:turn-id v)))) %))))))))

(defn- new-turn-id [] (str "t-" (subs (str (random-uuid)) 0 6)))

(defn prompt!
  "Start a turn and return its :turn/id. Turns sent while one runs are queued
   by clajent, up to 4; past that the request fails with :busy. With
   :timeout-ms the turn is interrupted if it runs longer."
  [id text & {:keys [timeout-ms]}]
  (need-session! id)
  (let [conn (need-conn! id)
        ctx (registry/intercept :session/prompt {:session/id id :prompt text})]
    (when-let [why (:veto ctx)]
      (fail! :vetoed (str why) :session/id id :veto why))
    (let [turn (try (cs/start-turn! conn {:prompt (:prompt ctx)})
                    (catch clojure.lang.ExceptionInfo e
                      (if (#{:busy :queue-full} (:reason (ex-data e)))
                        (fail! :busy (str id " already has the most turns it can queue") :session/id id)
                        (throw e))))
          turn-id (new-turn-id)]
      (swap! handles update-in [id :turns] (fnil conj []) {:id turn-id :turn turn})
      (events/publish! (cond-> {:event :session/turn-started :session/id id :turn/id turn-id :prompt (:prompt ctx)}
                         timeout-ms (assoc :timeout-ms timeout-ms)))
      (watch-turn! id turn-id turn timeout-ms)
      {:session/id id :turn/id turn-id :status :started})))

(defn interrupt!
  "Interrupt a turn: the given :turn/id, else the one running now."
  [id turn-id]
  (need-session! id)
  (let [turns (get-in @handles [id :turns])
        {tid :id turn :turn} (if turn-id (first (filter #(= turn-id (:id %)) turns)) (first turns))]
    (cond
      turn (do (cs/interrupt! turn)
               (events/publish! {:event :session/interrupt-requested :session/id id :turn/id tid :reason :request})
               {:session/id id :turn/id tid :status :interrupt-requested})
      turn-id (fail! :not-found (str "turn " turn-id " is not running on " id) :session/id id :turn/id turn-id)
      :else {:session/id id :status :no-running-turn})))

;; ---------------------------------------------------------------------------
;; Lifecycle
;; ---------------------------------------------------------------------------

(defn- opening [{:keys [provider cwd provider-options binary resume model]}]
  (let [d (get defaults provider)]
    (cond-> (merge (dissoc d :provider-options)
                   {:provider provider
                    :cwd cwd
                    :follow-up-limit 4
                    :provider-options (cond-> (merge (:provider-options d) provider-options)
                                        model (assoc :model model)
                                        resume (assoc :resume resume))})
      binary (assoc :binary binary))))

(defn- resolved-options
  "What the session was actually opened with, for the record and for resume."
  [{:keys [provider cwd provider-options binary]}]
  (cond-> {:provider provider :cwd cwd :provider-options (dissoc provider-options :resume)}
    (:model provider-options) (assoc :model (:model provider-options))
    binary (assoc :binary binary)))

(defn- watch-process!
  "Report a session whose process exits while the kernel still holds it.
   close! drops the handle first, so a deliberate close is not reported."
  [id conn]
  (future
    (loop []
      (Thread/sleep 1000)
      (when (identical? conn (get-in @handles [id :conn]))
        (let [{:keys [alive? exit-code]} (:connection (try (cs/snapshot conn) (catch Throwable _ nil)))]
          (if (false? alive?)
            (do (swap! handles dissoc id)
                (events/publish! {:event :session/failed :session/id id
                                  :error (str "the provider process exited"
                                              (when exit-code (str " with code " exit-code)))}))
            (recur)))))))

(defn- open-async! [id request on-open]
  (future
    (try
      (let [plan (opening request)
            opened (cs/open! plan 10000)]
        (if (= :opened (:status opened))
          (let [conn (:handle opened)
                thread-id (get-in opened [:opening-facts :thread :id])]
            (swap! handles assoc id {:conn conn :turns []})
            (when thread-id
              (events/publish! {:event :session/identified :session/id id :provider-session-id thread-id}))
            (on-open (resolved-options plan))
            (watch-process! id conn))
          (events/publish! {:event :session/failed :session/id id
                            :error (str "open failed: " (pr-str (or (get-in opened [:error :reason]) (:status opened))))})))
      (catch Throwable t
        (events/publish! {:event :session/failed :session/id id :error (ex-message t)})))))

(defn- new-id [] (str "s-" (subs (str (random-uuid)) 0 6)))

(defn create!
  "Open a session. Routing interceptors at :session/select-provider may fill in
   :provider; policy interceptors at :session/create may change the request or
   veto it."
  [request]
  (let [request (merge {:cwd (:cwd defaults)} request)
        routed (:request (registry/intercept :session/select-provider {:request request}))
        request (update routed :provider #(keyword (name (or % :claude))))
        ctx (registry/intercept :session/create {:request request :view (events/view)})]
    (when-let [why (:veto ctx)]
      (events/publish! {:event :session/rejected :request (dissoc request :binary) :reason why})
      (fail! :vetoed (str why) :veto why))
    (let [{:keys [provider cwd prompt title] :as request} (:request ctx)
          id (new-id)]
      (events/publish! {:event :session/created :session/id id
                        :session {:provider provider :cwd cwd
                                  :title (or title (some-> prompt (one-line 60)) id)}})
      (open-async! id request
                   (fn [options]
                     (events/publish! {:event :session/opened :session/id id :provider provider :options options})
                     (when prompt (prompt! id prompt))))
      {:session/id id :provider provider})))

(defn close! [id]
  (need-session! id)
  (if-let [conn (get-in @handles [id :conn])]
    (do (swap! handles dissoc id)
        (future (cs/close! conn)
                (events/publish! {:event :session/closed :session/id id}))
        {:session/id id :status :closing})
    (do (events/publish! {:event :session/closed :session/id id})
        {:session/id id :status :closed})))

(defn resume!
  "Reattach a detached Claude session to its provider session in a new process."
  [id]
  (let [{:keys [provider status provider-session-id cwd options]} (need-session! id)]
    (cond
      (not= :detached status) (fail! :invalid-state (str id " is " (name status) ", not detached") :session/id id)
      (not= :claude provider) (fail! :unsupported "only Claude sessions can be resumed (clajent has no Codex resume yet)" :session/id id)
      (nil? provider-session-id) (fail! :invalid-state "no provider session id was recorded" :session/id id)
      ;; reopen with the options it had, not today's defaults
      :else (do (open-async! id (assoc (or options {:provider :claude :cwd cwd}) :resume provider-session-id)
                             (fn [_] (events/publish! {:event :session/reattached :session/id id})))
                {:session/id id :status :reattaching}))))

(defn detach-orphans!
  "After a restart, sessions the journal shows as open have no process."
  []
  (doseq [[id s] (:sessions (events/view)) :when (model/open? s)]
    (events/publish! {:event :session/detached :session/id id})))

(defn close-all! []
  (doseq [[_ {:keys [conn]}] @handles]
    (try (cs/close! conn) (catch Throwable _ nil))))

(defn reset-state!
  "Close every session process and forget the handles. For tests."
  []
  (close-all!)
  (reset! handles {}))
