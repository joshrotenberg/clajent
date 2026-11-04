(ns clajent.tui
  "Session TUI, built on clajent.client. It renders the client's replica and
   sends ops; connecting, resuming and folding events are the client's job.

     bb tui                 the kernel daemon (started if needed)
     bb tui --port N        a kernel on that port
     bb tui --local         an embedded kernel in this process"
  (:require
   [clajent.client :as a]
   [clajent.client.daemon :as daemon]
   [clajent.tui.chat :as chat]
   [clajent.tui.common :as c]
   [clajent.tui.tasks :as tasks]
   [clajent.tui.style :as ui :refer [accent dim]]
   [babashka.cli :as cli]
   [charm.components.help :as help]
   [charm.components.spinner :as spinner]
   [charm.components.table :as table]
   [charm.components.text-input :as ti]
   [charm.components.viewport :as vp]
   [charm.message :as msg]
   [charm.program :as program]
   [charm.style.border :as border]
   [charm.style.core :as style]
   [charm.style.overlay :as overlay]
   [clojure.string :as str])
  (:import
   (java.util.concurrent LinkedBlockingQueue)))

(def now c/now)

(def status-meta
  {:opening  {:icon nil :color ui/yellow}
   :running  {:icon nil :color ui/green}
   :waiting  {:icon "◆" :color ui/yellow}
   :idle     {:icon "○" :color (style/hex "#89b4fa")}
   :failed   {:icon "✗" :color ui/red}
   :detached {:icon "◌" :color (style/hex "#fab387")}
   :closed   {:icon "■" :color 240}})

(defn status-icon [state {:keys [status]}]
  (let [{:keys [icon color]} (status-meta status {:icon "?" :color 244})]
    (style/styled (or icon (spinner/spinner-view (:spinner state))) :fg color)))

;; ---------------------------------------------------------------------------
;; Sessions in view
;; ---------------------------------------------------------------------------

(def filters [:live :all])

(defn visible [{:keys [view] which :filter}]
  (->> (vals (:sessions view))
       (filter #(or (= :all which) (not= :closed (:status %))))
       (sort-by :created >)
       vec))

(def columns
  [{:title "" :width 1}
   {:title "Session" :width 28}
   {:title "Agent" :width 6}
   {:title "Status" :width 8}
   {:title "Turns" :width 5}
   {:title "Seen" :width 4}])

(def left-width 76)

(defn row [state s]
  [(status-icon state s)
   (str/replace (str (:title s)) #"\s+" " ")
   (style/styled (name (:provider s)) :fg (ui/source-color (:provider s)))
   (style/styled (name (:status s)) :fg (:color (status-meta (:status s)) 244))
   (str (:turns s 0))
   (ui/fmt-ago (- (now) (:updated s 0)))])

(defn sync-table [state]
  (let [vs (visible state)
        idx (or (first (keep-indexed #(when (= (:selected-id state) (:id %2)) %1) vs)) 0)
        old (:table state)
        tbl (-> old (table/table-set-rows (mapv #(row state %) vs))
                (table/table-set-cursor idx)
                (ui/keep-cursor-visible (:offset old)))]
    (assoc state :table tbl :selected-id (:id (get vs (table/table-cursor tbl))))))

(defn selected [state] (get-in state [:view :sessions (:selected-id state)]))

(def flash c/flash)

(def screens [:sessions :tasks])

(defn sync-all [state] (-> state sync-table tasks/sync-table))

;; ---------------------------------------------------------------------------
;; Client plumbing: changes in, ops out, both off the UI thread
;; ---------------------------------------------------------------------------

(defn changes-cmd
  "Wait for the client to apply something, then take everything queued since."
  [^LinkedBlockingQueue q]
  (program/cmd (fn []
                 (let [first-e (.take q)]
                   {:type :changed :events (loop [es [first-e]]
                                             (if-let [e (.poll q)] (recur (conj es e)) es))}))))

(def send-op c/send-op)

(defn ext-keys
  "Extension commands that ask for a key, as {key op-spec}."
  [ops]
  (into {} (for [{:keys [tui] :as op} ops :when (:key tui)] [(:key tui) op])))

(defn from-client [state]
  (let [{:keys [view seq ops status label]} (a/state (:client state))]
    (assoc state :view view :seq seq :ops ops :status status :label label)))

;; ---------------------------------------------------------------------------
;; Update
;; ---------------------------------------------------------------------------

(def input c/input)

(def providers [:auto :claude :codex])

(defn session-op [state op & [params]]
  (if-let [id (:selected-id state)]
    (send-op state op (merge {:session/id id} params))
    [state nil]))

(defn first-request
  "The oldest pending request, named exactly so a stale reply is refused."
  [s]
  (some-> (:pending s) vals first (select-keys [:request-id :turn/id])))

(defn handle-modal [state m]
  (cond
    (msg/key-match? m "esc") [(assoc state :mode :normal) nil]
    (and (= :new (:mode state)) (msg/key-match? m "tab"))
    [(update state :provider #(ui/cycle-in providers %)) nil]
    (msg/key-match? m "enter")
    (let [text (str/trim (ti/value (:input state)))
          state (assoc state :mode :normal)]
      (case (:mode-was state)
        :new (send-op state :session/create
                      (cond-> {}
                        (not (str/blank? text)) (assoc :prompt text)
                        (not= :auto (:provider state)) (assoc :provider (:provider state))))
        :prompt (if (str/blank? text)
                  [state nil]
                  (send-op state :session/prompt {:session/id (:selected-id state) :prompt text}))))
    :else (let [[i cmd] (ti/text-input-update (:input state) m)] [(assoc state :input i) cmd])))

(defn handle-key [state m]
  (let [ext (ext-keys (:ops state))]
    (cond
      (#{:new :prompt} (:mode state)) (handle-modal state m)
      (= :confirm-close (:mode state))
      (if (msg/key-match? m "y")
        (session-op (assoc state :mode :normal) :session/close)
        [(assoc state :mode :normal) nil])
      (contains? tasks/modes (:mode state)) (tasks/handle-modal state m)
      ;; the chat takes every key; ctrl+c still quits
      (= :chat (:screen state)) (chat/handle-key state m)

      (msg/key-match? m "q") [state program/quit-cmd]
      (msg/key-match? m "tab") [(sync-all (update state :filter #(ui/cycle-in filters %))) nil]
      (msg/key-match? m "v") [(update state :screen #(ui/cycle-in screens %)) nil]
      (= :tasks (:screen state)) (or (tasks/handle-key state m) [state nil])
      (msg/key-match? m "enter") (if-let [id (:selected-id state)] (chat/open state id) [state nil])
      (msg/key-match? m "n") [(assoc state :mode :new :mode-was :new :input (input "first prompt (optional)")) nil]
      (msg/key-match? m "p") [(if (selected state)
                                (assoc state :mode :prompt :mode-was :prompt :input (input "prompt this session"))
                                state) nil]
      (msg/key-match? m "i") (session-op state :session/interrupt
                                         (some->> (selected state) :active first (hash-map :turn/id)))
      (msg/key-match? m "a") (session-op state :session/approve (first-request (selected state)))
      (msg/key-match? m "d") (session-op state :session/deny (first-request (selected state)))
      (msg/key-match? m "r") (session-op state :session/resume)
      (msg/key-match? m "x") [(if (selected state) (assoc state :mode :confirm-close) state) nil]
      (some (fn [[k _]] (msg/key-match? m k)) ext)
      (let [op (some (fn [[k op]] (when (msg/key-match? m k) op)) ext)]
        (if (= :session (get-in op [:tui :target]))
          (session-op state (:id op))
          (send-op state (:id op) {})))
      :else
      (let [[tbl cmd] (table/table-update (:table state) m)
            vs (visible state)]
        [(assoc state :table tbl :selected-id (:id (get vs (table/table-cursor tbl)))) cmd]))))

(defn on-changes [state events]
  (let [kinds (set (map :event events))
        state (cond-> (from-client state)
                (kinds :client/disconnected) (flash "kernel unreachable, retrying" true)
                (kinds :client/connected) (flash (let [c (some #(when (= :client/connected (:event %)) %) events)]
                                                   (cond (:resumed? c) (str "connected, resumed after seq " (:since c))
                                                         (:since c) "reconnected from a snapshot"
                                                         :else "connected"))))]
    [(-> state sync-all (chat/on-events events)) (changes-cmd (:changes state))]))

(defn update-fn [state m]
  (cond
    (msg/window-size? m)
    [(-> state (assoc :width (:width m) :height (:height m))
         (update :table #(assoc % :height (max 5 (- (:height m) 9))))
         (update :task-table #(assoc % :height (max 5 (- (:height m) 9))))
         sync-all)
     nil]

    (spinner/tick-msg? m)
    (let [[sp cmd] (spinner/spinner-update (:spinner state) m)]
      [(sync-all (assoc state :spinner sp)) cmd])

    (= :changed (:type m)) (on-changes state (:events m))

    (= :chat-opened (:type m)) [(chat/opened state (:chat m)) nil]

    (= :reply (:type m))
    (cond
      (:error m) [(flash state (:error m) true) nil]
      (= :task/spawn (:op m)) [(-> state (assoc :selected-task (get-in m [:result :task/id]) :screen :tasks)
                                   (flash (str "started " (get-in m [:result :task/id]))))
                               nil]
      (= :task/answer (:op m)) [(flash state (str (name (get-in m [:result :decision])) " "
                                                  (pr-str (get-in m [:result :request-id])))) nil]
      (and (= :session/create (:op m)) (:open-chat-on-create state))
      (chat/open (-> state (dissoc :open-chat-on-create) (assoc :selected-id (get-in m [:result :session/id])))
                 (get-in m [:result :session/id]))
      (= :session/create (:op m)) [(-> state (assoc :selected-id (get-in m [:result :session/id]))
                                       (flash (str "created " (get-in m [:result :session/id])
                                                   " on " (some-> m :result :provider name))))
                                   nil]
      :else [(flash state (str (name (:op m)) ": " (some-> m :result :status name))) nil])

    (msg/key-press? m) (handle-key state m)

    :else [state nil]))

;; ---------------------------------------------------------------------------
;; View
;; ---------------------------------------------------------------------------

(defn header [state]
  (let [tasks? (= :tasks (:screen state))
        counts (frequencies (map :status (vals (get-in state [:view (if tasks? :tasks :sessions)]))))
        meta (if tasks? tasks/status-meta status-meta)
        pill (fn [k] (style/styled (str (get counts k 0) " " (name k)) :fg (:color (meta k))))]
    (str (style/styled (if tasks? " ◇ clajent tasks " " ◇ clajent sessions ") :fg 235 :bg accent :bold true)
         "   "
         (str/join (style/render dim " · ")
                   (map pill (if tasks?
                               [:running :needs-input :succeeded :failed :timed-out :cancelled]
                               [:running :waiting :idle :opening :detached :failed :closed])))
         "\n\n"
         (str/join "  " (for [f filters]
                          (if (= f (:filter state))
                            (style/styled (str "[" (name f) "]") :fg accent :bold true)
                            (style/render dim (name f)))))
         "    "
         (if (= :live (:status state))
           (style/styled (str (:label state)) :fg ui/green)
           (style/styled (name (or (:status state) :connecting)) :fg ui/red))
         (style/render dim (str "  · seq " (:seq state) " · " (count (:ops state)) " ops")))))

(defn detail [state s w h]
  (if-not s
    (style/render dim (if (= :live (:status state)) "no sessions yet. n opens one." "waiting for the kernel…"))
    (let [{:keys [color]} (status-meta (:status s))
          meta-lines [(ui/kv "id" (:id s))
                      (ui/kv "status" (str (status-icon state s) " " (style/styled (name (:status s)) :fg color)
                                           (when-let [r (:last-result s)] (style/render dim (str "  last turn " (name r))))))
                      (ui/kv "agent" (str (style/styled (name (:provider s)) :fg (ui/source-color (:provider s)))
                                          (style/render dim (str "  " (or (:provider-session-id s) "no provider id yet")))))
                      (ui/kv "cwd" (ui/trunc (str (:cwd s)) (- w 10)))
                      (ui/kv "turns" (str (:turns s 0)))]
          pending (vals (:pending s))
          box (when (seq pending)
                (style/render (style/style :border border/rounded :border-fg ui/yellow :padding [0 1] :width (- w 4))
                              (str/join "\n" (concat [(style/styled (str (count pending) " waiting for approval") :fg ui/yellow :bold true)]
                                                     (for [{:keys [tool detail]} pending]
                                                       (ui/trunc (str tool "  " detail) (- w 8)))
                                                     [(style/render dim "a allow first · d deny first")]))))
          meta-lines (cond-> meta-lines box (conj "" box))
          log-h (max 3 (- h (count meta-lines) (if box (+ 3 (count pending)) 0) 2))
          lines (for [{:keys [ts text]} (:log s)]
                  (str (style/render dim (format "%tT" (java.util.Date. (long ts)))) "  " text))
          log (-> (vp/viewport (str/join "\n" lines) :width (- w 2) :height log-h)
                  vp/scroll-to-bottom vp/viewport-view)]
      (str/join "\n" (conj meta-lines "" (style/render dim "─ events ─") log)))))

(defn help-line [state]
  (let [{:keys [text error? until]} (:flash state)]
    (if (and text (< (now) until))
      (style/styled text :fg (if error? ui/red accent))
      (help/short-help-view
       (help/help (help/from-pairs
                   (case (:screen state)
                     :chat [["enter" "send"] ["esc" "stop, or leave when idle"] ["ctrl+o" "tool output"]
                            ["pgup/pgdn" "scroll"]]
                     :tasks (concat tasks/help-pairs [["v" "sessions"] ["tab" "filter"] ["q" "quit"]])
                     (concat [["enter" "chat"] ["n" "new"] ["p" "prompt"] ["a/d" "allow/deny"] ["i" "interrupt"] ["x" "close"] ["r" "resume"]]
                             (for [[k op] (sort (ext-keys (:ops state)))] [k (get-in op [:tui :label])])
                             [["v" "tasks"] ["tab" "filter"] ["q" "quit"]])))
                  :key-style (style/style :fg accent) :desc-style dim :separator-style dim
                  :width (:width state))))))

(def modal c/modal)

(defn view [state]
  (let [{:keys [width height]} state
        body-h (max 10 (- height 7))
        right-w (max 30 (- width left-width 4))
        tasks? (= :tasks (:screen state))
        screen (if (= :chat (:screen state))
                 (str (style/styled " ◇ clajent chat " :fg 235 :bg accent :bold true) "\n"
                      (chat/view state width (- height 3)) "\n" (help-line state))
                 (str (header state) "\n"
                    (style/join-horizontal
                     :top
                     (if tasks?
                       (ui/panel left-width body-h (str "Tasks (" (count (tasks/visible state)) ")")
                                 (table/table-view (:task-table state)))
                       (ui/panel left-width body-h (str "Sessions (" (count (visible state)) ")")
                                 (table/table-view (:table state))))
                     (ui/panel right-w body-h "Detail"
                               (if tasks?
                                 (tasks/detail state (tasks/selected state) right-w (dec body-h))
                                 (detail state (selected state) right-w (dec body-h)))))
                    "\n" (help-line state)))]
    (case (:mode state)
      :new (overlay/center-overlay
            screen (modal "New session"
                          (str (ti/text-input-view (:input state)) "\n\n"
                               (style/render dim "agent ")
                               (str/join "  " (for [p providers]
                                                (if (= p (:provider state))
                                                  (style/styled (str "[" (name p) "]") :fg accent :bold true)
                                                  (style/render dim (name p)))))
                               (style/render dim "   tab switch · enter open · esc cancel"))))
      :prompt (overlay/center-overlay
               screen (modal (str "Prompt " (:selected-id state))
                             (str (ti/text-input-view (:input state)) "\n\n"
                                  (style/render dim "enter send · esc cancel"))))
      :confirm-close (overlay/center-overlay
                      screen (modal (str "Close " (:selected-id state) "?")
                                    (style/render dim "stops its process · y confirm · any other key cancels")))
      (if-let [[title body] (tasks/modal-view state)]
        (overlay/center-overlay screen (modal title body))
        screen))))

(defn init [client & [{:keys [chat-defaults new-chat]}]]
  (let [[sp sp-cmd] (spinner/spinner-init (spinner/spinner :dots))
        q (LinkedBlockingQueue.)]
    (a/watch! client ::tui (fn [e _] (.offer q e)))
    (.offer q {:event :client/start})
    [{:client client :changes q
      :view {:sessions {}} :seq 0 :ops [] :status :connecting
      :mode :normal :provider :auto :filter :live :screen :sessions
      :cwd (System/getProperty "user.dir") :task-table (tasks/table-of) :selected-task nil
      ;; merged into every task this TUI starts (tests point :binary at a CLI double)
      :task-defaults {}
      :chat-defaults (or chat-defaults {})
      :width 120 :height 32 :spinner sp :selected-id nil :flash nil
      :input (input "")
      :table (table/table columns [] :cursor 0 :height 20
                          :header-style (style/style :fg 244 :bold true)
                          :cursor-style (style/style :bg 236 :bold true))}
     (program/batch sp-cmd (changes-cmd q))]))

(defn- with-new-chat
  "init, then start a session and open its chat (bb chat)."
  [[state cmd]]
  (let [[state chat-cmd] (chat/new-session state)]
    [state (program/batch cmd chat-cmd)]))

(defn -main [& args]
  (let [{:keys [port transit local state-dir chat provider model]}
        (cli/parse-opts args {:coerce {:port :long :provider :keyword}})
        codec (if transit :transit :edn)
        client (cond
                 local (a/connect :kernel :local)
                 port (a/connect :port port :codec codec)
                 :else (do (daemon/ensure! :state-dir state-dir)
                           (a/connect :state-dir state-dir :codec codec)))]
    (try
      (program/run {:init #(cond-> (init client {:chat-defaults {:provider provider :model model}})
                              chat with-new-chat)
                    :update #'update-fn :view #'view :alt-screen true})
      (finally (a/disconnect client)))))
