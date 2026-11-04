(ns clajent.tui.tasks
  "The TUI's tasks screen: tasks as they run, their receipts and session
   logs, and keys to answer, cancel, follow up, clean up and start tasks."
  (:require
   [clajent.client.text :as text]
   [clajent.protocol.tasks :as tm]
   [clajent.tui.common :as c]
   [clajent.tui.style :as ui :refer [accent dim]]
   [charm.components.spinner :as spinner]
   [charm.components.table :as table]
   [charm.components.text-input :as ti]
   [charm.components.viewport :as vp]
   [charm.message :as msg]
   [charm.style.core :as style]
   [clojure.string :as str]))

(def status-meta
  {:pending     {:icon nil :color ui/yellow}
   :running     {:icon nil :color ui/green}
   :needs-input {:icon "◆" :color ui/yellow}
   :succeeded   {:icon "✓" :color ui/green}
   :failed      {:icon "✗" :color ui/red}
   :timed-out   {:icon "⧗" :color (style/hex "#fab387")}
   :cancelled   {:icon "■" :color 240}
   :interrupted {:icon "◌" :color (style/hex "#fab387")}})

(defn status-icon [state {:keys [status]}]
  (let [{:keys [icon color]} (status-meta status {:icon "?" :color 244})]
    (style/styled (or icon (spinner/spinner-view (:spinner state))) :fg color)))

(def columns
  [{:title "" :width 1}
   {:title "Task" :width 30}
   {:title "Agent" :width 6}
   {:title "Profile" :width 9}
   {:title "Status" :width 11}
   {:title "Att" :width 3}])

(defn visible
  "Tasks newest first; :live hides those already cleaned up."
  [{:keys [view] which :filter}]
  (->> (vals (:tasks view))
       (filter #(or (= :all which) (not (:cleaned-up %))))
       (sort-by :created >)
       vec))

(defn- row [state t]
  [(status-icon state t)
   (str/replace (str (:title t)) #"\s+" " ")
   (style/styled (name (get-in t [:spec :provider] :claude)) :fg (ui/source-color (get-in t [:spec :provider])))
   (name (get-in t [:spec :profile] :read-only))
   (style/styled (name (:status t)) :fg (:color (status-meta (:status t)) 244))
   (str (count (:attempts t)))])

(defn table-of [] (table/table columns [] :cursor 0 :height 20
                               :header-style (style/style :fg 244 :bold true)
                               :cursor-style (style/style :bg 236 :bold true)))

(defn sync-table [state]
  (let [ts (visible state)
        idx (or (first (keep-indexed #(when (= (:selected-task state) (:id %2)) %1) ts)) 0)
        old (:task-table state)
        tbl (-> old (table/table-set-rows (mapv #(row state %) ts))
                (table/table-set-cursor idx)
                (ui/keep-cursor-visible (:offset old)))]
    (assoc state :task-table tbl :selected-task (:id (get ts (table/table-cursor tbl))))))

(defn selected [state] (get-in state [:view :tasks (:selected-task state)]))

;; ---------------------------------------------------------------------------
;; Detail
;; ---------------------------------------------------------------------------

(defn detail [state t w h]
  (if-not t
    (style/render dim "no tasks yet. n starts one in this directory.")
    (let [{:keys [color]} (status-meta (:status t))
          [first-line & more] (str/split-lines (text/receipt-text (tm/receipt t)))
          head (str (status-icon state t) " " (style/styled first-line :fg color))
          pending (vals (:pending t))
          box (c/pending-box pending w)
          log-h (max 4 (quot h 3))
          receipt-h (max 3 (- h log-h (c/box-height pending) 4))
          receipt (-> (vp/viewport (str/join "\n" more) :width (- w 2) :height receipt-h) vp/viewport-view)
          session (get-in state [:view :sessions (:session/id t)])]
      (str/join "\n" (cond-> [head receipt]
                       box (conj box)
                       true (conj (style/render dim (str "─ session " (or (:session/id t) "not open yet") " ─"))
                                  (c/log-view (:log session) w log-h)))))))

;; ---------------------------------------------------------------------------
;; Keys
;; ---------------------------------------------------------------------------

(def profiles [:read-only :edit :trusted])

(defn- task-op [state op & [params]]
  (if-let [id (:selected-task state)]
    (c/send-op state op (merge {:task/id id} params))
    [state nil]))

(defn- first-request [t]
  (some-> (:pending t) vals first :request-id))

(def modes #{:task-new :task-check :task-follow-up :task-confirm-cancel :task-confirm-clean-up})

(defn handle-modal
  "Keys while one of the tasks screen's modals is open."
  [state m]
  (let [mode (:mode state)
        done (assoc state :mode :normal)]
    (cond
      (msg/key-match? m "esc") [done nil]
      (= :task-confirm-cancel mode) (if (msg/key-match? m "y") (task-op done :task/cancel) [done nil])
      (= :task-confirm-clean-up mode) (cond (msg/key-match? m "y") (task-op done :task/clean-up)
                                            (msg/key-match? m "F") (task-op done :task/clean-up {:force true})
                                            :else [done nil])
      (and (= :task-new mode) (msg/key-match? m "tab"))
      [(update-in state [:new-task :profile] #(ui/cycle-in profiles %)) nil]
      (and (= :task-new mode) (msg/key-match? m "ctrl+w"))
      [(update-in state [:new-task :worktree] not) nil]
      (msg/key-match? m "enter")
      (let [value (str/trim (ti/value (:input state)))]
        (case mode
          :task-new (if (str/blank? value)
                      [state nil]
                      [(-> state (assoc-in [:new-task :prompt] value)
                           (assoc :mode :task-check :input (c/input "check command, e.g. bb test (optional)")))
                       nil])
          :task-check (let [{:keys [prompt profile worktree]} (:new-task state)
                            [program & args] (when-not (str/blank? value) (str/split value #"\s+"))]
                        (c/send-op done :task/spawn
                                   (cond-> (merge (:task-defaults state) {:prompt prompt :profile profile :cwd (:cwd state)})
                                     worktree (assoc :worktree true)
                                     program (assoc :check {:program program :args (vec args)}))))
          :task-follow-up (if (str/blank? value)
                            [state nil]
                            (task-op done :task/follow-up {:prompt value}))))
      :else (let [[i cmd] (ti/text-input-update (:input state) m)] [(assoc state :input i) cmd]))))

(defn handle-key
  "Keys on the tasks screen, or nil for keys it leaves to the frame."
  [state m]
  (let [t (selected state)]
    (cond
      (contains? modes (:mode state)) (handle-modal state m)
      (msg/key-match? m "n") [(assoc state :mode :task-new :input (c/input "the assignment")
                                     :new-task {:profile :read-only :worktree false})
                              nil]
      (msg/key-match? m "a") (if-let [r (first-request t)] (task-op state :task/answer {:request-id r :decision :allow}) [state nil])
      (msg/key-match? m "d") (if-let [r (first-request t)] (task-op state :task/answer {:request-id r :decision :deny}) [state nil])
      (msg/key-match? m "c") [(if (and t (not (tm/finished? t))) (assoc state :mode :task-confirm-cancel) state) nil]
      (msg/key-match? m "f") [(if (and t (tm/finished? t))
                                (assoc state :mode :task-follow-up :input (c/input "the next assignment"))
                                state)
                              nil]
      (msg/key-match? m "x") [(if (and t (tm/finished? t)) (assoc state :mode :task-confirm-clean-up) state) nil]
      (some #(msg/key-match? m %) ["up" "down" "j" "k" "pgup" "pgdown" "home" "end" "g" "G"])
      (let [[tbl cmd] (table/table-update (:task-table state) m)
            ts (visible state)]
        [(assoc state :task-table tbl :selected-task (:id (get ts (table/table-cursor tbl)))) cmd])
      :else nil)))

(def help-pairs
  [["n" "new task"] ["a/d" "allow/deny"] ["f" "follow up"] ["c" "cancel"] ["x" "clean up"]])

(defn modal-view
  "The open modal's title and body, or nil."
  [state]
  (case (:mode state)
    :task-new [(str "New task in " (ui/trunc (str (:cwd state)) 40))
               (str (ti/text-input-view (:input state)) "\n\n"
                    (style/render dim "profile ") (c/choices profiles (get-in state [:new-task :profile]))
                    "\n" (style/render dim "worktree ") (if (get-in state [:new-task :worktree]) "yes" "no")
                    (style/render dim "\n\ntab profile · ctrl+w worktree · enter next · esc cancel"))]
    :task-check ["Check command"
                 (str (ti/text-input-view (:input state)) "\n\n"
                      (style/render dim "runs after each attempt; a failure is sent back. enter start · esc cancel"))]
    :task-follow-up [(str "Follow up " (:selected-task state))
                     (str (ti/text-input-view (:input state)) "\n\n" (style/render dim "enter send · esc cancel"))]
    :task-confirm-cancel [(str "Cancel " (:selected-task state) "?")
                          (style/render dim "interrupts its turn · y confirm · any other key keeps it")]
    :task-confirm-clean-up [(str "Clean up " (:selected-task state) "?")
                            (style/render dim (str "closes its session and removes its worktree (the branch stays)\n"
                                                   "y clean up · F also discard uncommitted changes · any other key keeps it"))]
    nil))
