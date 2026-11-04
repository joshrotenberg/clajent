(ns clajent.tui.chat
  "The TUI's chat screen: one kernel session as a conversation, modeled on
   pi's interactive mode. A transcript of prompts, streamed responses, tool
   calls with their results, approvals and errors; an editor at the bottom;
   a footer with the folder, session and model.

   The transcript is a fold over the session's kernel events (native frames
   included), rebuilt from the kernel's event buffer when a chat opens.

   Keys: enter sends (or queues while the agent works), esc stops the
   current turn (or leaves when idle), ctrl+o expands tool output,
   pgup/pgdown scroll, a/d answer a pending request. /new /sessions /tasks
   /quit are commands."
  (:require
   [clajent.tui.common :as c]
   [clajent.tui.style :as ui :refer [accent dim]]
   [charm.components.spinner :as spinner]
   [charm.components.text-input :as ti]
   [charm.message :as msg]
   [charm.program :as program]
   [charm.style.border :as border]
   [charm.style.core :as style]
   [clojure.string :as str]))

;; ---------------------------------------------------------------------------
;; Transcript: a fold over one session's events
;; ---------------------------------------------------------------------------

(defn empty-chat [session-id] {:session-id session-id :entries [] :streaming "" :expanded? false :scroll 0})

(defn- summary [input]
  (some #(when-let [v (get input %)] (first (str/split-lines (str v))))
        ["command" "file_path" "path" "pattern" "url" "query" "description" "prompt"]))

(defn- result-text [content]
  (if (string? content) content (str/join "\n" (keep #(get % "text") content))))

(defn- add [chat entry] (update chat :entries conj entry))

(defn- update-tool [chat tool-id f]
  (update chat :entries (fn [es] (mapv #(if (and (= :tool (:kind %)) (= tool-id (:id %))) (f %) %) es))))

(defn- claude-frame [chat {:keys [event-type native]}]
  (case event-type
    "stream_event" (let [ev (get native "event")]
                     (case (get ev "type")
                       "message_start" (assoc chat :streaming "")
                       "content_block_delta" (if (= "text_delta" (get-in ev ["delta" "type"]))
                                               (update chat :streaming str (get-in ev ["delta" "text"]))
                                               chat)
                       chat))
    "assistant" (if (get native "parent_tool_use_id")
                  chat
                  (reduce (fn [ch {:strs [type text id name input]}]
                            (case type
                              "text" (if (str/blank? text) ch (-> ch (add {:kind :assistant :text text}) (assoc :streaming "")))
                              "tool_use" (add ch {:kind :tool :id id :name name :summary (summary input)})
                              ch))
                          chat (get-in native ["message" "content"])))
    "user" (reduce (fn [ch {:strs [type tool_use_id content is_error]}]
                     (if (= "tool_result" type)
                       (update-tool ch tool_use_id #(assoc % :result (result-text content) :error? (boolean is_error)))
                       ch))
                   chat (let [cs (get-in native ["message" "content"])] (when (sequential? cs) cs)))
    "system" (if (= "init" (get native "subtype")) (assoc chat :model (get native "model")) chat)
    chat))

(defn- codex-frame [chat {:keys [method params]}]
  (case method
    "item/agentMessage/delta" (update chat :streaming str (get params "delta"))
    "item/completed"
    (let [{:strs [type id text command aggregatedOutput exitCode changes]} (get params "item")]
      (case type
        "agentMessage" (-> chat (add {:kind :assistant :text text}) (assoc :streaming ""))
        "commandExecution" (add chat {:kind :tool :id id :name "exec"
                                      :summary (if (sequential? command) (str/join " " command) (str command))
                                      :result aggregatedOutput :error? (and (int? exitCode) (not (zero? exitCode)))})
        "fileChange" (add chat {:kind :tool :id id :name "edit" :summary (str/join ", " (map #(get % "path") changes))})
        chat))
    chat))

(declare apply-event)

(defn fold
  "Fold an event into a chat once: events at or below the chat's :seq are
   already in it."
  [chat e]
  (if (and (:seq e) (<= (:seq e) (:seq chat 0)))
    chat
    (cond-> (apply-event chat e) (:seq e) (assoc :seq (:seq e)))))

(defn apply-event
  "Fold one kernel event into a chat."
  [chat {:keys [event] :as e}]
  (if (not= (:session-id chat) (:session/id e))
    chat
    (case event
      :session/turn-started (-> chat (add {:kind :user :text (:prompt e)}) (assoc :streaming ""))
      :session/native (case (:provider e)
                        :claude (if (= :root (:queue e))
                                  (claude-frame chat (:frame e))
                                  ;; tool results and the init frame (the model) arrive on the side queue
                                  (if (#{"user" "system"} (get-in e [:frame :event-type])) (claude-frame chat (:frame e)) chat))
                        :codex (codex-frame chat (:frame e))
                        chat)
      :session/approval-requested (add chat {:kind :approval :request-id (:request-id e) :tool (:tool e)
                                             :detail (:detail e) :status :pending})
      :session/approval-decided (update chat :entries
                                        (fn [es] (mapv #(if (and (= :approval (:kind %)) (= (:request-id e) (:request-id %)))
                                                          (assoc % :status (:decision e) :by (:by e))
                                                          %)
                                                       es)))
      :session/turn-completed
      (let [{:keys [status answer error]} (:result e)
            last-text (:text (last (filter #(= :assistant (:kind %)) (:entries chat))))
            chat (assoc chat :streaming "")]
        (cond
          (not= :completed status) (add chat {:kind :error :text (str "turn " (name status) (when error (str ": " error)))})
          (and answer (not= (str/trim (str last-text)) (str/trim answer))) (add chat {:kind :assistant :text answer})
          :else chat))
      :session/failed (add chat {:kind :error :text (str "session failed: " (:error e))})
      :session/closed (add chat {:kind :notice :text "session closed"})
      chat)))

;; ---------------------------------------------------------------------------
;; Rendering
;; ---------------------------------------------------------------------------

(defn wrap
  "Word-wrap text to width, keeping its line breaks."
  [text width]
  (mapcat (fn [line]
            (if (<= (count line) width)
              [line]
              (loop [words (str/split line #" ") cur "" out []]
                (if-let [w (first words)]
                  (let [nxt (if (str/blank? cur) w (str cur " " w))]
                    (cond
                      (<= (count nxt) width) (recur (rest words) nxt out)
                      (str/blank? cur) (recur (rest words) "" (into out (map #(apply str %) (partition-all width w))))
                      :else (recur words "" (conj out cur))))
                  (cond-> out (not (str/blank? cur)) (conj cur))))))
          (str/split-lines (str text))))

(defn- markdown-lines
  "Plain text with a little Markdown: headings bold, code fences dim."
  [text width]
  (let [in-code (volatile! false)]
    (for [line (wrap text width)]
      (cond
        (str/starts-with? (str/triml line) "```") (do (vswap! in-code not) (style/render dim line))
        @in-code (style/styled line :fg (style/hex "#94e2d5"))
        (re-find #"^#{1,6} " line) (style/styled (str/replace line #"^#+ " "") :bold true)
        :else line))))

(defn- indent [prefix lines] (map #(str prefix %) lines))

(defn- entry-lines [entry width expanded?]
  (let [{:keys [kind text name summary result error? status by tool detail]}
        (reduce-kv (fn [m k v] (assoc m k (if (string? v) (c/clean v) v))) {} entry)]
  (case kind
    :user (cons "" (indent (style/styled "› " :fg accent :bold true) (map #(style/styled % :fg accent) (wrap text (- width 2)))))
    :assistant (cons "" (markdown-lines text width))
    :tool (let [head (str (style/styled "⏺ " :fg (if error? ui/red ui/green)) (style/styled name :bold true)
                          (when summary (style/render dim (str " " (ui/trunc summary (- width (count name) 4))))))
                out (when (seq (str/trim (str result)))
                      (let [ls (str/split-lines (str/trimr result))]
                        (if expanded?
                          (take 40 ls)
                          [(str (first ls) (when (next ls) (style/render dim (str "  (+" (count (rest ls)) " lines, ctrl+o)"))))])))]
            (cons head (indent (style/render dim "  ⎿ ") (map #(ui/trunc % (- width 6)) out))))
    :approval (let [[label color] (case status
                                    :pending ["waiting for you" ui/yellow]
                                    :allow [(str "allowed by " by) ui/green]
                                    :deny [(str "denied by " by) ui/red])]
                [(str (style/styled "? " :fg ui/yellow :bold true) tool " "
                      (style/render dim (ui/trunc detail (- width (count (str tool)) (count label) 6)))
                      "  " (style/styled label :fg color))])
    :error ["" (style/styled (str "✗ " text) :fg ui/red)]
    :notice ["" (style/render dim (str "· " text))]
    [])))

(defn transcript-lines [state chat width]
  (let [running? (#{:running :opening} (get-in state [:view :sessions (:session-id chat) :status]))]
    (concat (mapcat #(entry-lines % width (:expanded? chat)) (:entries chat))
            (when (seq (:streaming chat)) (cons "" (markdown-lines (c/clean (:streaming chat)) width)))
            (when running? ["" (str (spinner/spinner-view (:spinner state)) (style/render dim " working · esc to stop"))]))))

(defn- pending [state chat]
  (vals (get-in state [:view :sessions (:session-id chat) :pending])))

(defn view
  "The chat screen in width x height."
  [state width height]
  (let [chat (:chat state)
        s (get-in state [:view :sessions (:session-id chat)])
        footer (style/render dim (str (ui/trunc (str (:cwd s)) 50) "  ·  " (:session-id chat) "  ·  "
                                      (some-> (:provider s) name) " " (or (:model chat) "") "  ·  " (some-> (:status s) name)))
        waiting (first (pending state chat))
        editor (if waiting
                 (style/render (style/style :border border/rounded :border-fg ui/yellow :padding [0 1] :width (- width 2))
                               (str (style/styled (str "Allow " (:tool waiting) "?") :fg ui/yellow :bold true) "  "
                                    (ui/trunc (c/clean (:detail waiting)) (- width 30))
                                    "\n" (style/render dim "a allow · d deny")))
                 (style/render (style/style :border border/rounded :border-fg 240 :padding [0 1] :width (- width 2))
                               (ti/text-input-view (:input state))))
        editor-h (count (str/split-lines editor))
        body-h (max 3 (- height editor-h 2))
        lines (vec (transcript-lines state chat (- width 2)))
        end (max 0 (- (count lines) (:scroll chat)))
        visible (subvec lines (max 0 (- end body-h)) end)
        pad (repeat (- body-h (count visible)) "")]
    (str/join "\n" (concat pad visible [editor footer]))))

;; ---------------------------------------------------------------------------
;; Keys
;; ---------------------------------------------------------------------------

(defn open-cmd
  "Rebuild a chat from the kernel's buffered events for its session."
  [client session-id]
  (program/cmd
   (fn []
     (loop [since 0 chat (empty-chat session-id)]
       (let [{:keys [events has-more] last-seq :seq} (try ((requiring-resolve 'clajent.client/events) client :since since :limit 256)
                                                          (catch Exception _ {:events [] :has-more false}))
             chat (reduce fold chat events)]
         (if (and has-more (seq events))
           (recur last-seq chat)
           {:type :chat-opened :chat chat}))))))

(defn editor-input [] (c/input "message, or /new /sessions /tasks /quit"))

(defn open
  "Show the chat for a session; its transcript arrives with :chat-opened."
  [state session-id]
  [(assoc state :screen :chat :chat (assoc (empty-chat session-id) :loading true :held []) :input (editor-input))
   (open-cmd (:client state) session-id)])

(defn opened
  "The rebuilt chat, plus the live events that arrived while it loaded."
  [state loaded]
  (let [held (get-in state [:chat :held])]
    (if (= (:session-id loaded) (get-in state [:chat :session-id]))
      (assoc state :chat (reduce fold loaded held))
      state)))

(defn on-events
  "Live events: held while the chat loads, folded in after."
  [state events]
  (cond
    (nil? (:chat state)) state
    (get-in state [:chat :loading]) (update-in state [:chat :held] into events)
    :else (update state :chat #(reduce fold % events))))

(defn new-session [state]
  (let [{:keys [provider model]} (:chat-defaults state)]
    (c/send-op (assoc state :open-chat-on-create true) :session/create
               (cond-> (merge (:task-defaults state)
                              {:cwd (:cwd state) :provider (or provider :claude)})
                 model (assoc :model model)
                 (not= :codex provider) (assoc :provider-options {:include-partial-messages true})))))

(defn- command [state text]
  (case (first (str/split text #"\s+"))
    "/new" (new-session (assoc state :input (editor-input)))
    "/sessions" [(assoc state :screen :sessions :input (editor-input)) nil]
    "/tasks" [(assoc state :screen :tasks :input (editor-input)) nil]
    "/quit" [state program/quit-cmd]
    [(c/flash state (str "unknown command " text) true) nil]))

(defn handle-key [state m]
  (let [chat (:chat state)
        sid (:session-id chat)
        s (get-in state [:view :sessions sid])
        waiting (first (pending state chat))]
    (cond
      (and waiting (msg/key-match? m "a"))
      (c/send-op state :session/approve {:session/id sid :request-id (:request-id waiting) :turn/id (:turn/id waiting)})
      (and waiting (msg/key-match? m "d"))
      (c/send-op state :session/deny {:session/id sid :request-id (:request-id waiting) :turn/id (:turn/id waiting)})
      waiting [state nil]
      (msg/key-match? m "esc") (if (#{:running :waiting} (:status s))
                                 (c/send-op state :session/interrupt {:session/id sid})
                                 [(assoc state :screen :sessions) nil])
      (msg/key-match? m "ctrl+o") [(update-in state [:chat :expanded?] not) nil]
      (msg/key-match? m "pgup") [(update-in state [:chat :scroll] + 10) nil]
      (msg/key-match? m "pgdown") [(update-in state [:chat :scroll] #(max 0 (- % 10))) nil]
      (msg/key-match? m "enter")
      (let [text (str/trim (ti/value (:input state)))]
        (cond
          (str/blank? text) [state nil]
          (str/starts-with? text "/") (command state text)
          :else (c/send-op (-> state (assoc :input (editor-input)) (assoc-in [:chat :scroll] 0))
                           :session/prompt {:session/id sid :prompt text})))
      :else (let [[i cmd] (ti/text-input-update (:input state) m)] [(assoc state :input i) cmd]))))
