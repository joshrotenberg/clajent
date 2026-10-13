(ns electric-starter-app.main
  (:require [clojure.string :as str]
            [hyperfiddle.electric3 :as e]
            [hyperfiddle.electric-dom3 :as dom]
            [lab.dashboard :as data]
            [lab.attention :as attention]
            [lab.code-ui :as code-ui]
            #?(:clj [lab.project-lead :as lead])
            #?(:clj [lab.turn-context :as turn-context])
            #?(:clj [lab.dashboard-state :as backend])))

;; Client-only UI state. Workspace data lives in backend/!state on the server.
(def max-message 2000)
(defonce !drafts (atom {}))
(defonce !error (atom nil))
(defonce !manager-open (atom nil))
(def max-task-title 120)
(def max-task-acceptance 2000)
(defonce !lead-task (atom {:title "" :acceptance ""}))

;; Routing: #/ , #/p/<project-id> , #/p/<project-id>/i/<item-id>

(defn parse-hash [hash]
  (let [path (-> (or hash "") (str/replace #"^#/?" "") (str/replace #"/+$" ""))
        parts (if (str/blank? path) [] (str/split path #"/"))]
    (cond
      (empty? parts) {:view :overview}
      (= path "code") {:view :code}
      (and (= 2 (count parts)) (= "p" (first parts)))
      {:view :project :project-id (nth parts 1)}
      (and (= 3 (count parts)) (= "p" (nth parts 0)) (= "lead" (nth parts 2)))
      {:view :project :project-id (nth parts 1) :focus-lead? true}
      (and (= 4 (count parts)) (= "p" (nth parts 0)) (= "i" (nth parts 2)))
      {:view :item :project-id (nth parts 1) :item-id (nth parts 3)}
      :else {:view :not-found})))

(defn resolve-route [state route]
  (let [project (some->> (:project-id route) (data/project-by-id state))
        item (when (and project (:item-id route)) (data/item-by-id project (:item-id route)))]
    (case (:view route)
      :overview route
      :code route
      :project (if project (assoc route :project project) {:view :not-found})
      :item (if item (assoc route :project project :item item) {:view :not-found})
      {:view :not-found})))

(defn project-href [project-id] (str "#/p/" project-id))
(defn item-href [project-id item-id] (str "#/p/" project-id "/i/" item-id))

(defn page-title [{:keys [view project item]}]
  (str (case view
         :overview "Overview"
         :code "Clajent code work"
         :project (:name project)
         :item (str (:title item) " / " (:name project))
         "Not found")
       " / Team dashboard"))

(defn set-title! [title]
  #?(:cljs (set! (.-title js/document) title)
     :clj title))

;; Derived data

(defn team-items [project]
  (filterv #(and (not (:needs-user? %)) (#{:blocked :decision} (:status %))) (:items project)))

(defn attention-pairs [state]
  (vec (for [project (:projects state)
             entry (attention/entries project)]
         [project entry])))

(defn advanceable? [project]
  (boolean (some #(#{:in-progress :next} (:status %)) (:items project))))

(defn agent-activity [project provider]
  (some #(when (and (= :in-progress (:status %)) (= provider (:owner %))) (:title %))
        (:items project)))

(defn count-status [projects status]
  (count (mapcat #(data/items-with-status % status) projects)))

(defn needs-you? [{:keys [status needs-user?]}]
  (boolean (and needs-user? (#{:blocked :decision} status))))

(defn snippet-text [item]
  (when item
    (str (:title item)
         (when (#{:blocked :decision} (:status item))
           (if (:needs-user? item) " (needs you)" " (team)")))))

(def lead-phase-labels
  {:idle "Idle" :planning "Planning" :working "Working" :reviewing "Reviewing"
   :attention "Needs attention" :caught-up "Caught up"})

(def backlog-status-labels
  {:ready "Ready" :working "Working" :done "Done" :blocked "Blocked"})

(def backlog-pill-classes
  {:ready "pill-next" :working "pill-in-progress" :done "pill-done" :blocked "pill-blocked"})

(defn format-minutes [minutes]
  (cond
    (not (pos-int? minutes)) "an unknown interval"
    (and (zero? (mod minutes 60)) (>= minutes 60))
    (let [hours (quot minutes 60)] (str hours (if (= 1 hours) " hour" " hours")))
    :else (str minutes (if (= 1 minutes) " minute" " minutes"))))

(defn format-time [epoch-ms]
  #?(:cljs (.toLocaleString (js/Date. epoch-ms) js/undefined
                            #js {:dateStyle "medium" :timeStyle "short"})
     :clj (str epoch-ms)))

(defn wake-blocker [{:keys [active? phase cycles-completed cycle-limit]}]
  (cond
    active? "A lead turn is already running."
    (= :attention phase) "The lead needs attention before it can run again."
    (>= (or cycles-completed 0) (or cycle-limit 0)) "This trial has used all of its cycles."
    :else nil))

(defn task-draft-error [{:keys [title acceptance]}]
  (cond
    (str/blank? title) "Enter a title."
    (> (count title) max-task-title) (str "Title must be at most " max-task-title " characters.")
    (str/blank? acceptance) "Describe what an acceptable result looks like."
    (> (count acceptance) max-task-acceptance) (str "Acceptance must be at most " max-task-acceptance " characters.")
    :else nil))

(defn handle-result! [command result]
  (if (:ok result)
    (do (reset! !error nil)
        (when (= :message (:action command))
          (swap! !drafts (fn [drafts]
                           (if (= (:text command) (get drafts (:scope command)))
                             (dissoc drafts (:scope command))
                             drafts))))
        (when (= :add-lead-task (:action command))
          (swap! !lead-task (fn [task]
                              (if (= (select-keys command [:title :acceptance]) task)
                                {:title "" :acceptance ""}
                                task)))))
    (reset! !error (or (:error result) "That action could not be completed."))))

#?(:clj
   (defn run-command! [command]
     (try
       (backend/command! command)
       (catch Throwable error
         {:ok false :error (or (ex-message error) "The server could not complete that action.")}))))

;; Components

(e/defn Action [label detail command disabled? class-name]
  (e/client
    (dom/button
      (dom/props {:type "button" :class class-name :disabled disabled?})
      (dom/span (dom/props {:class "btn-label"}) (dom/text label))
      (when detail
        (dom/span (dom/props {:class "btn-detail"}) (dom/text detail)))
      (e/for [[ack _] (dom/On-all "click" (fn [_] true))]
        (let [command (e/snapshot command)
              result (e/server (run-command! command))]
          (when result
            (handle-result! command result)
            (ack)))))))

(e/defn StatusPill [item]
  (e/client
    (let [status (:status item)]
      (dom/span
        (dom/props {:class (str "pill pill-" (name status) (when (needs-you? item) " pill-attention"))})
        (dom/text (if (needs-you? item)
                    (str (data/status-label status) ", needs you")
                    (data/status-label status)))))))

(e/defn ItemRow [project-id item]
  (e/client
    (dom/a
      (dom/props {:class (str "row" (when (needs-you? item) " row-attention")) :href (item-href project-id (:id item))})
      (dom/span
        (dom/props {:class "row-main"})
        (dom/span (dom/props {:class "row-title"}) (dom/text (:title item)))
        (dom/span (dom/props {:class "row-summary"}) (dom/text (:summary item))))
      (dom/span
        (dom/props {:class "row-meta"})
        (StatusPill item)
        (dom/span (dom/props {:class "row-owner"}) (dom/text (:owner item) " · " (:updated-label item)))))))

(e/defn ItemList [heading note items project-id empty-text tone]
  (e/client
    (dom/section
      (dom/props {:class (str "block " tone)})
      (dom/div
        (dom/props {:class "block-head"})
        (dom/div
          (dom/h2 (dom/text heading))
          (when note (dom/p (dom/props {:class "block-note"}) (dom/text note))))
        (dom/span (dom/props {:class "count"}) (dom/text (count items))))
      (if (empty? items)
        (dom/p (dom/props {:class "empty"}) (dom/text empty-text))
        (dom/ul
          (dom/props {:class "rows"})
          (e/for-by :id [item items]
            (dom/li (ItemRow project-id item))))))))

(defn attention-href [project-id entry]
  (if (= :lead (:kind entry)) (str (project-href project-id) "/lead")
      (item-href project-id (get-in entry [:item :id]))))

(defn focus-lead! []
  #?(:cljs (when-let [heading (.getElementById js/document "lead-heading")]
             (.scrollIntoView heading)
             (.focus heading))
     :clj nil))

(defn focus-lead-after-render! [node]
  #?(:cljs (js/requestAnimationFrame
             (fn [] (when (.-isConnected node) (.scrollIntoView node) (.focus node))))
     :clj nil))

(e/defn AttentionRow [project-id project-name entry]
  (e/client
    (dom/a
      (dom/props {:class "row row-attention" :href (attention-href project-id entry)})
      (when (= :lead (:kind entry)) (dom/On "click" (fn [_] (focus-lead!)) nil))
      (dom/span
        (dom/props {:class "row-main"})
        (when project-name (dom/span (dom/props {:class "row-project"}) (dom/text project-name)))
        (dom/span (dom/props {:class "row-title"}) (dom/text (:title entry)))
        (dom/span (dom/props {:class "row-summary"}) (dom/text (:summary entry))))
      (dom/span
        (dom/props {:class "row-meta"})
        (if (= :lead (:kind entry))
          (dom/span (dom/props {:class "pill pill-attention"}) (dom/text "Inspect lead"))
          (StatusPill (:item entry)))))))

(e/defn ProjectAttention [project-id entries]
  (e/client
    (dom/section
      (dom/props {:class "block attention-block"})
      (dom/div
        (dom/props {:class "block-head"})
        (dom/div
          (dom/h2 (dom/text "Needs you"))
          (dom/p (dom/props {:class "block-note"}) (dom/text "Work decisions, blockers and project leads needing inspection.")))
        (dom/span (dom/props {:class "count"}) (dom/text (count entries))))
      (if (seq entries)
        (dom/ul
          (dom/props {:class "rows"})
          (e/for-by :key [entry entries]
            (dom/li (AttentionRow project-id nil entry))))
        (dom/p (dom/props {:class "empty"}) (dom/text "Nothing is waiting on you in this project."))))))

(e/defn Snippet [label text tone]
  (e/client
    (dom/div
      (dom/props {:class (str "snippet " tone)})
      (dom/span (dom/props {:class "snippet-label"}) (dom/text label))
      (dom/span (dom/props {:class "snippet-text"}) (dom/text (or text "None"))))))

(e/defn ProjectCard [project]
  (e/client
    (let [{:keys [id name description color agents updated-label]} project
          done (data/items-with-status project :done)
          working (data/items-with-status project :in-progress)
          upcoming (data/items-with-status project :next)
          blockers (data/items-with-status project :blocked)
          decisions (data/items-with-status project :decision)
          attention (attention/entries project)
          title-id (str "card-" id "-title")
          desc-id (str "card-" id "-desc")]
      (dom/a
        (dom/props {:class (str "card tone-" color (when (seq attention) " card-attention"))
                    :href (project-href id)
                    :aria-labelledby title-id
                    :aria-describedby desc-id})
        (dom/div
          (dom/props {:class "card-head"})
          (dom/div
            (dom/h3 (dom/props {:id title-id :class "card-title"}) (dom/text name))
            (dom/p (dom/props {:class "card-desc"}) (dom/text description)))
          (cond
            (seq attention)
            (dom/span (dom/props {:class "flag"}) (dom/text (count attention) " need you"))
            :else
            (dom/span (dom/props {:class "flag flag-calm"}) (dom/text "On track"))))
        (dom/p
          (dom/props {:id desc-id :class "sr-only"})
          (dom/text (count working) " in progress, " (count upcoming) " coming up, "
                    (count attention) " needing you, " (count done) " done."))
        (dom/div
          (dom/props {:class "card-section"})
          (dom/span (dom/props {:class "eyebrow"}) (dom/text "Agents"))
          (dom/ul
            (dom/props {:class "agents compact"})
            (e/for-by :id [agent agents]
              (dom/li
                (dom/span (dom/props {:class (str "mark mark-" (str/lower-case (:provider agent))) :aria-hidden "true"})
                          (dom/text (subs (:provider agent) 0 1)))
                (dom/span
                  (dom/props {:class "agent-text"})
                  (dom/strong (dom/text (:provider agent)))
                  (dom/span (dom/text (:assignment agent))))))))
        (dom/div
          (dom/props {:class "snippets"})
          (Snippet "Now" (if (seq working) (str/join " · " (map :title working)) "Nothing in progress") "s-now")
          (Snippet "Done" (:title (first done)) "s-done")
          (Snippet "Next" (:title (first upcoming)) "s-next")
          (Snippet "Blockers" (or (:summary (attention/lead-notice project)) (snippet-text (first blockers))) (if (or (attention/lead-notice project) (some :needs-user? blockers)) "s-attention" "s-blocked"))
          (Snippet "Decisions" (snippet-text (first decisions)) (if (some :needs-user? decisions) "s-attention" "s-decision")))
        (dom/div
          (dom/props {:class "card-foot"})
          (dom/span (dom/text (count done) " done · " (count working) " in progress · " (count upcoming) " next"))
          (dom/span (dom/text updated-label)))))))

(e/defn Stat [label value tone]
  (e/client
    (dom/div
      (dom/props {:class (str "stat " tone)})
      (dom/span (dom/props {:class "stat-value"}) (dom/text value))
      (dom/span (dom/props {:class "stat-label"}) (dom/text label)))))

(e/defn Overview [state]
  (e/client
    (let [projects (:projects state)
          pairs (attention-pairs state)]
      (dom/div
        (dom/props {:class "page"})
        (dom/div
          (dom/props {:class "page-head"})
          (dom/div
            (dom/p (dom/props {:class "eyebrow"}) (dom/text "Workspace"))
            (dom/h1 (dom/text "Overview"))
            (dom/p (dom/props {:class "lede"})
                   (dom/text (count projects) " projects. What finished, what is next, and what needs you.")))
          (dom/div
            (dom/props {:class "stats"})
            (Stat "In progress" (count-status projects :in-progress) "")
            (Stat "Coming up" (count-status projects :next) "")
            (Stat "Need you" (count pairs) (if (seq pairs) "stat-attention" ""))
            (Stat "Done" (count-status projects :done) "")))
        (dom/section
          (dom/props {:class "projects-section" :aria-labelledby "projects-heading"})
          (dom/div
            (dom/props {:class "section-head"})
            (dom/h2 (dom/props {:id "projects-heading"}) (dom/text "Projects")))
          (dom/div
            (dom/props {:class "card-grid"})
            (e/for-by :id [project projects]
              (ProjectCard project))))
        (dom/section
          (dom/props {:class (str "block attention-block" (when (empty? pairs) " calm"))})
          (dom/div
            (dom/props {:class "block-head"})
            (dom/div
              (dom/h2 (dom/text "Needs your input"))
              (dom/p (dom/props {:class "block-note"}) (dom/text "Work decisions, blockers and project leads needing inspection.")))
            (dom/span (dom/props {:class "count"}) (dom/text (count pairs))))
          (if (empty? pairs)
            (dom/p (dom/props {:class "empty"}) (dom/text "Nothing needs you right now. The team is handling the rest."))
            (dom/ul
              (dom/props {:class "rows"})
              (e/for-by (fn [[p entry]] [(:id p) (:key entry)]) [[project entry] pairs]
                (dom/li (AttentionRow (:id project) (:name project) entry))))))))))

(e/defn TextList [heading entries empty-text]
  (e/client
    (dom/div
      (dom/h3 (dom/text heading))
      (if (seq entries)
        (dom/ul
          (e/for-by first [[_ entry] (map-indexed vector entries)]
            (dom/li (dom/text entry))))
        (dom/p (dom/props {:class "empty"}) (dom/text empty-text))))))

(e/defn LeadTaskForm []
  (e/client
    (let [task (e/watch !lead-task)
          problem (task-draft-error task)]
      (dom/div
        (dom/props {:class "lead-task-form" :role "group" :aria-labelledby "lead-task-heading"})
        (dom/h3 (dom/props {:id "lead-task-heading"}) (dom/text "Add document work"))
        (dom/p (dom/props {:class "block-note"})
               (dom/text "The lead produces a written artifact for review. It does not edit repositories."))
        (dom/label (dom/props {:for "lead-task-title"}) (dom/text "Title"))
        (dom/input
          (dom/props {:id "lead-task-title" :type "text" :maxlength max-task-title :value (:title task)
                      :autocomplete "off"})
          (dom/On "input" (fn [event]
                            (let [v (-> event .-target .-value)
                                  v (if (> (count v) max-task-title) (subs v 0 max-task-title) v)]
                              (swap! !lead-task assoc :title v)
                              v))
                  nil))
        (dom/label (dom/props {:for "lead-task-acceptance"}) (dom/text "Acceptance"))
        (dom/textarea
          (dom/props {:id "lead-task-acceptance" :rows 3 :maxlength max-task-acceptance :value (:acceptance task)
                      :placeholder "What a reviewer should be able to confirm in the written result"})
          (dom/On "input" (fn [event]
                            (let [v (-> event .-target .-value)
                                  v (if (> (count v) max-task-acceptance) (subs v 0 max-task-acceptance) v)]
                              (swap! !lead-task assoc :acceptance v)
                              v))
                  nil))
        (dom/div
          (dom/props {:class "composer-actions"})
          (dom/span (dom/props {:class "hint"})
                    (dom/text (count (:title task)) " / " max-task-title " title · "
                              (count (:acceptance task)) " / " max-task-acceptance " acceptance"))
          (Action "Add to backlog" nil
                  {:action :add-lead-task :title (:title task) :acceptance (:acceptance task)}
                  (some? problem) "primary small"))))))

(e/defn LeadControls [lead brief backlog focus-lead?]
  (e/client
    (let [{:keys [phase session schedule-enabled? interval-minutes maintenance-minutes mode
                  next-wake-at cycles-completed cycle-limit last-summary last-error active?]} lead
          blocker (wake-blocker lead)
          configure (fn [enabled? mode interval maintenance]
                      {:action :configure-lead :enabled? enabled? :mode mode
                       :interval-minutes interval :maintenance-minutes maintenance})]
      (dom/section
        (dom/props {:class "block lead-controls" :aria-labelledby "lead-heading"})
        (dom/div
          (dom/props {:class "block-head"})
          (dom/div
            (dom/h2
              (dom/props {:id "lead-heading" :tabindex "-1"})
              (dom/text "Project lead")
              (when focus-lead? (focus-lead-after-render! dom/node)))
            (dom/p (dom/props {:class "block-note"})
                   (dom/text "Claude lead. Runs only while this local server is running. An idle backlog does not incur model calls.")))
          (dom/span (dom/props {:class (str "pill lead-phase lead-phase-" (name phase))})
                    (dom/text (get lead-phase-labels phase (name phase)) (when active? " · turn running"))))
        (when last-error
          (dom/p (dom/props {:class "lead-error" :role "alert"}) (dom/text last-error)))
        (when-not (str/blank? last-summary)
          (dom/div
            (dom/props {:class "lead-summary"})
            (dom/span (dom/props {:class "eyebrow"}) (dom/text "Last summary"))
            (dom/p (dom/text last-summary))))
        (dom/dl
          (dom/props {:class "lead-facts"})
          (dom/div
            (dom/dt (dom/text "Cycles"))
            (dom/dd (dom/text (or cycles-completed 0) " of " cycle-limit " in this trial")))
          (dom/div
            (dom/dt (dom/text "Schedule"))
            (dom/dd (dom/text (cond
                                (not schedule-enabled?) "Paused; runs only when woken"
                                (= :maintenance mode) (str "Maintenance, every " (format-minutes maintenance-minutes))
                                :else (str "Active, every " (format-minutes interval-minutes))))))
          (dom/div
            (dom/dt (dom/text "Next check"))
            (dom/dd (dom/text (if (and schedule-enabled? next-wake-at) (format-time next-wake-at) "Not scheduled"))))
          (when-some [id (:id session)]
            (dom/div
              (dom/dt (dom/text "Lead session"))
              (dom/dd (dom/props {:class "run-fact"}) (dom/text id)))))
        (dom/p (dom/props {:class "block-note"})
               (dom/text "First trial: at most " cycle-limit " cycles, at most 2 workers per cycle. A wake with ready work consumes provider usage."))
        (dom/div
          (dom/props {:class "lead-actions"})
          (Action "Wake lead now" "Consumes provider usage" {:action :wake-lead} (some? blocker) "primary")
          (Action "Pause lead" "No new calls; a running turn finishes and is saved" {:action :pause-lead}
                  (not (or schedule-enabled? active?)) "ghost"))
        (when blocker
          (dom/p (dom/props {:class "block-note"}) (dom/text blocker)))
        (dom/div
          (dom/props {:class "lead-presets" :role "group" :aria-label "Schedule"})
          (Action "Active" "Check every 15 minutes"
                  (configure true :active 15 maintenance-minutes)
                  (and schedule-enabled? (= :active mode) (= 15 interval-minutes)) "small")
          (Action "Maintenance" "Check every 4 hours"
                  (configure true :maintenance interval-minutes 240)
                  (and schedule-enabled? (= :maintenance mode) (= 240 maintenance-minutes)) "small")
          (Action "Pause schedule" "Wake manually only"
                  (configure false mode interval-minutes maintenance-minutes)
                  (not schedule-enabled?) "small"))
        (dom/details
          (dom/props {:class "lead-brief"})
          (dom/summary (dom/text "Brief and settled decisions"))
          (dom/div
            (dom/props {:class "lead-brief-body"})
            (dom/div
              (dom/h3 (dom/text "Goal"))
              (dom/p (dom/props {:class "prose"}) (dom/text (or (:goal brief) "No goal recorded."))))
            (TextList "Settled decisions" (:decisions brief) "None recorded.")
            (TextList "Constraints" (:constraints brief) "None recorded.")))
        (dom/div
          (dom/props {:class "lead-backlog"})
          (dom/h3 (dom/text "Lead backlog"))
          (if (empty? backlog)
            (dom/p (dom/props {:class "empty"}) (dom/text "The backlog is empty."))
            (dom/ul
              (dom/props {:class "rows"})
              (e/for-by :id [task backlog]
                (dom/li
                  (dom/props {:class "row backlog-row"})
                  (dom/span
                    (dom/props {:class "row-main"})
                    (dom/span (dom/props {:class "row-title"}) (dom/text (:title task)))
                    (dom/span (dom/props {:class "row-summary"}) (dom/text (:acceptance task))))
                  (dom/span
                    (dom/props {:class "row-meta"})
                    (dom/span (dom/props {:class (str "pill " (get backlog-pill-classes (:status task) ""))})
                              (dom/text (get backlog-status-labels (:status task) (name (:status task)))))))))))
        (LeadTaskForm)))))

(defn context-time [timestamp]
  #?(:cljs (.toLocaleString (js/Date. timestamp))
     :clj (str timestamp)))

(e/defn TurnContext [project-id turn-id]
  (e/client
    (let [!open (atom false) open? (e/watch !open)]
      (dom/div
        (dom/props {:class "turn-context"})
        (dom/button
          (dom/props {:type "button" :class "context-toggle" :aria-expanded (str open?)})
          (dom/text (if open? "Hide saved context" "Inspect saved context"))
          (dom/On "click" (fn [_] (swap! !open not)) nil))
        (when open?
          (let [result (e/server (turn-context/inspect @backend/!state (:artifact-dir backend/runtime) project-id turn-id))]
            (dom/div
              (dom/props {:class "turn-context-body"})
              (dom/h3 (dom/text "Saved project context"))
              (if (= :available (:status result))
                (let [reference (:reference result)]
                  (dom/p (dom/props {:class "block-note"})
                         (dom/text "Saved when this cycle's prompts were constructed. This does not confirm provider delivery. File size and SHA-256 verified. This shared PROJECT section excludes per-turn instructions, task details and worker results."))
                  (dom/p (dom/text (:bytes reference) " bytes · "
                                  (context-time (:created-at reference))))
                  (dom/details
                    (dom/summary (dom/text "Snapshot details"))
                    (dom/p (dom/props {:class "context-path"}) (dom/text "Cycle: " (:cycle-id reference)))
                    (dom/p (dom/props {:class "context-path"}) (dom/text "SHA-256: " (:sha256 reference))))
                  (dom/pre (dom/props {:class "saved-context-text" :tabindex "0"}) (dom/text (:text result))))
                (dom/p
                  (dom/props {:class "context-notice"})
                  (dom/strong
                    (dom/text (case (:status result)
                                :not-recorded "Not recorded. " :missing "Missing file. "
                                :mismatch "Verification failed. " :not-found "Turn unavailable. " "Unavailable. ")))
                  (dom/text (:message result)))))))))))

(e/defn LeadTurns [project-id turns]
  (e/client
    (when (seq turns)
      (dom/details
        (dom/props {:class "block lead-turns"})
        (dom/summary (dom/text "Recent lead and worker turns"))
        (dom/ul
          (dom/props {:class "rows"})
          (e/for-by :id [turn (reverse (take-last 8 turns))]
            (dom/li
              (dom/props {:class "row backlog-row"})
              (dom/div
                (dom/props {:class "row-main"})
                (dom/span (dom/props {:class "row-title"})
                          (dom/text (str/capitalize (name (:provider turn))) " · " (name (:kind turn))))
                (dom/span (dom/props {:class "row-summary"})
                          (dom/text (or (:error turn) (when (not= :running (:status turn)) "Terminal result recorded.") (:activity turn) "Awaiting provider activity")))
                (TurnContext project-id (:id turn)))
              (dom/div
                (dom/props {:class "row-meta"})
                (dom/span (dom/props {:class "pill"}) (dom/text (name (:status turn))))
                (when-let [duration (:duration-ms turn)]
                  (dom/span (dom/text (js/Math.round (/ duration 1000)) "s")))
                (dom/span (dom/text (:event-count turn) " activity updates"))
                (when-let [session-id (get-in turn [:session :id])]
                  (dom/span (dom/props {:class "run-fact"}) (dom/text session-id)))))))))))

(e/defn ContextPreview [pid lead-state]
  (e/client
    (let [preview (e/server (lead/context-preview (e/watch backend/!state) pid))
          available? (= :available (:status preview))
          budget (:budget preview)
          omitted (:omitted budget)]
      (dom/section
        (dom/props {:class "block context-preview" :aria-labelledby "context-heading"})
        (dom/div
          (dom/props {:class "context-head"})
          (dom/h2 (dom/props {:id "context-heading"}) (dom/text "Current project context"))
          (dom/span
            (dom/props {:class (str "chip " (if (and available? (:complete? budget)) "chip-sim" "chip-attention"))})
            (dom/text (if available? (if (:complete? budget) "Complete" "Partial")
                          (if (= :over-budget (:status preview)) "Too large" "Unavailable")))))
        (dom/p (dom/props {:class "block-note"})
               (dom/text "Computed from current project state. Opening this preview does not send it to an agent or start work."))
        (when-let [notice (cond
                            (:active? lead-state) "A cycle is running. This view reflects current state, not the snapshot that cycle received."
                            (>= (:cycles-completed lead-state) (:cycle-limit lead-state)) "The trial cap is exhausted. No further cycle is authorized."
                            (= :attention (:phase lead-state)) "The lead needs inspection before another cycle can start.")]
          (dom/p (dom/props {:class "context-notice"}) (dom/text notice)))
        (if available?
          (dom/div
            (dom/p (dom/props {:class "context-size"})
                   (dom/text (.toLocaleString (:bytes budget) "en-US") " / "
                             (.toLocaleString (:max-bytes budget) "en-US") " bytes"))
            (dom/progress
              (dom/props {:max (:max-bytes budget) :value (:bytes budget)
                          :aria-label "Project context budget used"}))
            (dom/p (dom/props {:class "block-note"})
                   (dom/text "Project context only; task instructions and worker results add to the final prompt."))
            (dom/div
              (dom/props {:class "context-counts"})
              (e/for-by first [[label key] [["Tasks" :tasks] ["Decisions" :decisions] ["Notes" :notes] ["Artifact references" :artifacts] ["Prior summary" :prior-summary]]]
                (dom/span (dom/text label ": " (get-in preview [:included key])))))
            (when (zero? (:ready-tasks preview))
              (dom/p (dom/props {:class "context-notice"})
                     (dom/text "No ready task is visible in this context. A cycle cannot start work from this view.")))
            (dom/details
              (dom/summary (dom/text "What is left out"))
              (if (:complete? budget)
                (dom/p (dom/props {:class "block-note"}) (dom/text "Nothing omitted from this project context."))
                (dom/div
                  (dom/ul
                    (e/for-by first [[status n] (sort-by first (:tasks omitted))]
                      (dom/li (dom/text n " " (name status) " task(s)")))
                    (e/for-by first [[key label] [[:notes "note(s)"] [:artifact-refs "artifact reference(s)"] [:prior-summary "prior summary"]]]
                      (when (pos? (get omitted key))
                        (dom/li (dom/text (get omitted key) " " label)))))
                  (dom/p (dom/props {:class "block-note"})
                         (dom/text "Omitted material remains in project state. Absence here does not mean it does not exist.")))))
            (dom/details
              (dom/summary (dom/text "Included artifact references"))
              (if (seq (:artifacts preview))
                (dom/ul
                  (e/for-by :task-id [artifact (:artifacts preview)]
                    (dom/li
                      (dom/a (dom/props {:href (item-href pid (:task-id artifact))})
                             (dom/text (:task-id artifact)))
                      (dom/span (dom/props {:class "context-path"}) (dom/text (:path artifact))))))
                (dom/p (dom/props {:class "block-note"}) (dom/text "No artifact references included."))))
            (dom/details
              (dom/summary (dom/text "Inspect exact context"))
              (dom/pre (dom/text (:text preview)))))
          (dom/div
            (dom/p (dom/props {:class "context-notice"}) (dom/text (:message preview)))
            (when (= :over-budget (:status preview))
              (dom/p (dom/text (:bytes preview) " required bytes / " (:max-bytes preview) " allowed")))))))))

(e/defn ProjectPage [project focus-lead?]
  (e/client
    (let [pid (:id project)
          attention (attention/entries project)
          team (team-items project)]
      (dom/div
        (dom/props {:class (str "page tone-" (:color project))})
        (dom/div
          (dom/props {:class "page-head project-head"})
          (dom/div
            (dom/p (dom/props {:class "eyebrow"}) (dom/text "Project · updated " (str/lower-case (:updated-label project))))
            (dom/h1 (dom/text (:name project)))
            (dom/p (dom/props {:class "lede"}) (dom/text (:description project)))
            (dom/p (dom/props {:class "goal"})
                   (dom/span (dom/props {:class "eyebrow"}) (dom/text "Goal"))
                   (dom/span (dom/text (:goal project)))))
          (dom/div
            (dom/props {:class "stats"})
            (Stat "In progress" (count (data/items-with-status project :in-progress)) "")
            (Stat "Coming up" (count (data/items-with-status project :next)) "")
            (Stat "Need you" (count attention) (if (seq attention) "stat-attention" ""))
            (Stat "Done" (count (data/items-with-status project :done)) "")))
        (dom/section
          (dom/props {:class "agents-strip" :aria-label "Agents on this project"})
          (dom/ul
            (dom/props {:class "agents"})
            (e/for-by :id [agent (:agents project)]
              (dom/li
                (dom/span (dom/props {:class (str "mark mark-" (str/lower-case (:provider agent))) :aria-hidden "true"})
                          (dom/text (subs (:provider agent) 0 1)))
                (dom/span
                  (dom/props {:class "agent-text"})
                  (dom/strong (dom/text (:provider agent)))
                  (dom/span (dom/text (:assignment agent)))
                  (dom/span (dom/props {:class "agent-now"})
                            (dom/text (if (:lead project)
                                        (if (= "lead" (:id agent))
                                          (get lead-phase-labels (get-in project [:lead :phase]) "Project lead")
                                          (let [task (data/item-by-id project (:id agent))]
                                            (cond
                                              (= :done (:status task)) "Finished; worker released"
                                              (:artifact-text task) "Artifact retained for review"
                                              (= :in-progress (:status task)) "Working on assigned task"
                                              :else "Between tasks")))
                                        (if-some [t (agent-activity project (:provider agent))]
                                          (str "Working on: " t) "Between tasks")))))))))
        (when (:lead project)
          (LeadControls (:lead project) (:brief project) (:backlog project) focus-lead?)
          (ContextPreview pid (:lead project))
          (LeadTurns pid (:turns project)))
        (when (= "clajent" pid)
          (dom/section
            (dom/props {:class "block live-controls"})
            (dom/h2 (dom/text "Live project experiment"))
            (dom/p (dom/props {:class "block-note"})
                   (dom/text "Two real, read-only assessments. Both see the same captured source; each has a different focus. No work starts when you open this page."))
            (if (= :ready (:run-phase project))
              (Action "Start Claude + Codex" "Runs both assignments using your installed CLIs" {:action :start-live} false "primary")
              (dom/p (dom/text "Experiment: " (name (:run-phase project)) ". Open an assignment for activity, results or cancellation.")))
            (when-some [snapshot (:snapshot-id project)]
              (dom/p (dom/props {:class "run-fact"}) (dom/text "Source snapshot: " snapshot)))))
        (dom/div
          (dom/props {:class "split"})
          (ProjectAttention pid attention)
          (ItemList "Handled by the team" "Open questions and blockers the team owns."
                    team pid "No open team blockers or decisions." "team-block"))
        (dom/div
          (dom/props {:class "lanes"})
          (ItemList "In progress" nil (data/items-with-status project :in-progress) pid "Nothing is in progress." "lane")
          (ItemList (if (= "clajent" pid) "Assignments & proposed next steps" "Coming up") (when (= "clajent" pid) "Proposals are not automatically scheduled.") (data/items-with-status project :next) pid "The queue is empty." "lane")
          (ItemList "Completed" nil (data/items-with-status project :done) pid "Nothing completed yet." "lane"))))))

(e/defn RunReport [item]
  (e/client
    (dom/section
      (dom/props {:class "block run-report"})
      (dom/h2 (dom/text "Agent turn"))
      (dom/p (dom/props {:class "block-note"})
             (dom/text "Status: " (name (:run-phase item)) " · " (or (:event-count item) 0) " observed updates"))
      (when (#{:running :stopping} (:run-phase item))
        (Action "Cancel turn" "Request process termination" {:action :cancel-live :item-id (:id item)}
                (= :stopping (:run-phase item)) "ghost small"))
      (when-some [session (:session item)]
        (dom/p (dom/props {:class "run-fact"}) (dom/text "Native session: " (:id session))))
      (when-some [result (:result item)]
        (dom/p (dom/props {:class "run-fact"})
               (dom/text "Clajent: " (name (:status result)) " · " (:duration-ms result) " ms · report check: "
                         (name (:status (:contract item))))))
      (when-some [observer (:observer item)]
        (dom/p (dom/props {:class "run-fact"})
               (dom/text "Observer: " (pr-str (select-keys observer [:overflow-count :discarded-count :in-flight?])))))
      (when-some [report (:report item)]
        (dom/p (dom/props {:class "block-note"})
               (dom/text "Agent-reported findings. Local checks verified the report shape, snapshot ID and reference bounds, not the substantive claims."))
        (e/for-by identity [field ["done" "next" "blockers" "decisions"]]
          (dom/div
            (dom/h3 (dom/text ({"done" "Existing capabilities" "next" "Proposed next steps" "blockers" "Blockers" "decisions" "Decisions"} field)))
            (if (seq (get report field))
              (dom/ul
                (e/for-by identity [entry (get report field)]
                  (dom/li (dom/text (if (string? entry) entry (get entry "text"))))))
              (dom/p (dom/props {:class "empty"}) (dom/text "None reported.")))))
        (dom/h3 (dom/text "Source evidence"))
        (dom/ul
          (e/for-by identity [reference (get report "evidence")]
            (dom/li
              (dom/code (dom/text (get reference "file") ":" (get reference "line")))
              (dom/p (dom/text (get reference "note"))))))))))

(e/defn ItemPage [project item]
  (e/client
    (let [pid (:id project)
          iid (:id item)
          status (:status item)]
      (dom/div
        (dom/props {:class (str "page tone-" (:color project))})
        (dom/div
          (dom/props {:class "page-head"})
          (dom/div
            (dom/p (dom/props {:class "eyebrow"}) (dom/text (:name project) " · work item"))
            (dom/h1 (dom/text (:title item)))
            (dom/div
              (dom/props {:class "item-meta"})
              (StatusPill item)
              (dom/span (dom/text "Owner: " (:owner item)))
              (dom/span (dom/text "Updated " (str/lower-case (:updated-label item)))))))
        (dom/div
          (dom/props {:class "item-layout"})
          (dom/div
            (dom/props {:class "item-main"})
            (cond
              (and (:live? project) (or (:proposal? item) (= :blocked status)))
              (dom/section
                (dom/props {:class "block attention-block"})
                (dom/h2 (dom/text (if (:proposal? item) "Proposed work" "Turn needs attention")))
                (dom/p (dom/text "Review the evidence and leave a project note. No follow-up or retry is launched automatically.")))

              (and (= :decision status) (:needs-user? item))
              (dom/section
                (dom/props {:class "block attention-block"})
                (dom/h2 (dom/text "Your decision"))
                (dom/p (dom/props {:class "block-note"}) (dom/text "Choose one option. This records the choice in the simulated workspace."))
                (dom/div
                  (dom/props {:class "choices"})
                  (e/for-by :id [choice (:choices item)]
                    (Action (:label choice) (:detail choice)
                            {:action :decide :project-id pid :item-id iid :choice-id (:id choice)}
                            false "choice"))))

              (and (= :blocked status) (:needs-user? item))
              (dom/section
                (dom/props {:class "block attention-block"})
                (dom/h2 (dom/text "This blocker needs you"))
                (dom/p (dom/props {:class "block-note"}) (dom/text "Once resolved, the item moves back into the upcoming queue."))
                (dom/div
                  (dom/props {:class "block-actions"})
                  (Action "Mark blocker resolved" nil {:action :unblock :project-id pid :item-id iid} false "primary")))

              (= :decision status)
              (dom/section
                (dom/props {:class "block team-block"})
                (dom/h2 (dom/text "Handled by the team"))
                (dom/p (dom/props {:class "block-note"}) (dom/text "The team is gathering evidence. You will be asked only if a product tradeoff remains.")))

              (= :blocked status)
              (dom/section
                (dom/props {:class "block team-block"})
                (dom/h2 (dom/text "Handled by the team"))
                (dom/p (dom/props {:class "block-note"}) (dom/text "No action is needed from you.")))

              :else nil)
            (when (:run-item? item) (RunReport item))
            (when-some [artifact (:artifact-text item)]
              (dom/section
                (dom/props {:class "block artifact-block" :aria-labelledby "artifact-heading"})
                (dom/h2 (dom/props {:id "artifact-heading"}) (dom/text "Written artifact"))
                (dom/p (dom/props {:class "block-note"})
                       (dom/text (if (or (:revision-requested? item) (:previous-artifact? item))
                                   "Previous artifact retained below while revised work is pending."
                                   (case (:review-status item)
                                   :accepted "Accepted by the project lead. Shown as plain text."
                                   :rejected "Rejected by the project lead. Candidate retained for inspection."
                                   "Candidate artifact. The project lead has not accepted it yet."))))
                (when (and (:lead-task? item) (#{:accepted :rejected} (:review-status item)) (not (:revision-requested? item)))
                  (Action "Request revision" (or (data/revision-blocker project item) "Retain this artifact and return the task to the backlog")
                          {:action :revise-lead-task :item-id (:id item)}
                          (some? (data/revision-blocker project item)) "small"))
                (when-some [path (:artifact-path item)]
                  (dom/p (dom/props {:class "run-fact"}) (dom/text "Saved at: " path)))
                (dom/pre (dom/props {:class "artifact-text" :tabindex "0"}) (dom/text artifact))))
            (when-some [resolution (:resolution item)]
              (dom/section
                (dom/props {:class "block resolved-block"})
                (dom/h2 (dom/text "Decision recorded"))
                (dom/p (dom/text resolution))))
            (dom/section
              (dom/props {:class "block"})
              (dom/h2 (dom/text "Summary"))
              (dom/p (dom/props {:class "prose"}) (dom/text (:summary item))))
            (dom/section
              (dom/props {:class "block"})
              (dom/h2 (dom/text "Details"))
              (dom/p (dom/props {:class "prose"}) (dom/text (:detail item)))))
          (dom/section
            (dom/props {:class "block history"})
            (dom/div
              (dom/props {:class "block-head"})
              (dom/h2 (dom/text "History"))
              (dom/span (dom/props {:class "count"}) (dom/text (count (:history item)))))
            (dom/ol
              (dom/props {:class "timeline"})
              (e/for-by :id [event (reverse (:history item))]
                (dom/li
                  (dom/span (dom/props {:class "timeline-label"}) (dom/text (:label event)))
                  (dom/p (dom/text (:text event))))))
            (dom/a (dom/props {:class "back-link" :href (project-href pid)})
                   (dom/text "Back to " (:name project)))))))))

(e/defn NotFound []
  (e/client
    (dom/div
      (dom/props {:class "page not-found"})
      (dom/p (dom/props {:class "eyebrow"}) (dom/text "Not found"))
      (dom/h1 (dom/text "This page does not exist"))
      (dom/p (dom/props {:class "lede"}) (dom/text "The project or item may have been removed, or the link is incorrect."))
      (dom/a (dom/props {:class "button primary" :href "#/"}) (dom/text "Back to overview")))))

(e/defn Breadcrumb [route]
  (e/client
    (let [{:keys [view project item]} route]
      (dom/nav
        (dom/props {:class "crumbs" :aria-label "Breadcrumb"})
        (dom/ol
          (dom/li (dom/a (dom/props {:href "#/" :aria-current (when (= :overview view) "page")}) (dom/text "Overview")))
          (when project
            (dom/li (dom/a (dom/props {:href (project-href (:id project)) :aria-current (when (= :project view) "page")})
                           (dom/text (:name project)))))
          (when item
            (dom/li (dom/a (dom/props {:href (item-href (:id project) (:id item)) :aria-current "page"})
                           (dom/text (:title item)))))
          (when (= :code view)
            (dom/li (dom/span (dom/props {:aria-current "page"}) (dom/text "Code work"))))
          (when (= :not-found view)
            (dom/li (dom/span (dom/props {:aria-current "page"}) (dom/text "Not found")))))))))

(e/defn ProjectTabs [projects current-id]
  (e/client
    (dom/nav
      (dom/props {:class "tabs" :aria-label "Projects"})
      (e/for-by :id [project projects]
        (let [n (count (attention/entries project))]
          (dom/a
            (dom/props {:href (project-href (:id project))
                        :class (str "tab tone-" (:color project))
                        :aria-current (when (= current-id (:id project)) "page")})
            (dom/span (dom/props {:class "tab-dot" :aria-hidden "true"}))
            (dom/text (:name project))
            (when (pos? n)
              (dom/span (dom/props {:class "tab-count"}) (dom/text n " need you")))))))))

(e/defn Manager [state scope project open?]
  (e/client
    (let [messages (get-in state [:messages scope] [])
          drafts (e/watch !drafts)
          draft (get drafts scope "")]
      (dom/aside
        (dom/props {:id "manager" :class "manager" :aria-labelledby "manager-title" :hidden (not open?)})
        (dom/div
          (dom/props {:class "manager-head"})
          (dom/div
            (dom/p (dom/props {:class "eyebrow"}) (dom/text "Project updates & notes"))
            (dom/h2 (dom/props {:id "manager-title"}) (dom/text (if project (:name project) "Whole workspace")))
            (dom/p (dom/props {:class "manager-note"})
                   (dom/text (cond
                               (:lead project)
                               "Notes accompany the next cycle with ready work. They do not start or interrupt a turn."
                               project "Shared by this project and its items."
                               :else "Workspace-wide. Open a project for a focused thread."))))
          (dom/button
            (dom/props {:type "button" :class "ghost small" :aria-controls "manager"})
            (dom/text "Hide")
            (dom/On "click" (fn [_] (reset! !manager-open false)) nil)))
        (dom/div
          (dom/props {:class "messages" :aria-live "polite"})
          (dom/div
            (dom/props {:class "message-stack"})
            (e/for-by :id [message messages]
              (dom/article
                (dom/props {:class (str "message " (name (:role message)))})
                (dom/div (dom/props {:class "message-role"})
                         (dom/text (case (:role message) :user "You" :system "Project update" "Manager (simulated)")))
                (dom/p (dom/text (:text message)))))))
        (dom/div
          (dom/props {:class "composer"})
          (dom/label (dom/props {:for "manager-input"}) (dom/text "Leave a project note"))
          (dom/textarea
            (dom/props {:id "manager-input" :rows 3 :maxlength max-message :value draft
                        :placeholder "Record context or a decision for the next step"})
            (dom/On "input" (fn [event]
                              (let [v (-> event .-target .-value)
                                    v (if (> (count v) max-message) (subs v 0 max-message) v)]
                                (swap! !drafts assoc scope v)
                                v))
                    nil))
          (dom/div
            (dom/props {:class "composer-actions"})
            (dom/span (dom/props {:class "hint"}) (dom/text (count draft) " / " max-message
                                (if (:lead project)
                                  " · sent with the next work cycle"
                                  " · saved locally, not sent to agents")))
            (Action "Send" nil {:action :message :scope scope :text draft} (str/blank? draft) "primary")))))))

(e/defn Main [ring-request]
  (let [state (e/server (e/watch backend/!state))
        code-state (e/server (e/watch backend/!code-state))]
    (e/client
      (let [hash (binding [dom/node js/window]
                   (dom/On "hashchange"
                           (fn [_] (.scrollTo js/window 0 0) (.-hash js/window.location))
                           (.-hash js/window.location)))
            route (resolve-route state (parse-hash hash))
            view (:view route)
            project (:project route)
            scope (if project (:id project) :all)
            wide? (.-matches (.matchMedia js/window "(min-width: 960px)"))
            manager-pref (e/watch !manager-open)
            open? (if (nil? manager-pref) wide? manager-pref)
            error (e/watch !error)
            attention-count (count (attention-pairs state))]
        (set-title! (page-title route))
        (binding [dom/node js/document.body]
          (dom/div
            (dom/props {:class (str "app" (when open? " manager-open"))})
            (dom/header
              (dom/props {:class "topbar"})
              (dom/a
                (dom/props {:class "brand" :href "#/" :aria-label "Team dashboard overview"})
                (dom/span (dom/props {:class "brand-mark" :aria-hidden "true"}) (dom/text "E"))
                (dom/span (dom/props {:aria-hidden "true"}) (dom/text "Team dashboard")))
              (dom/span (dom/props {:class "chip chip-sim"}) (dom/text "Project leads · local server"))
              (ProjectTabs (:projects state) (:id project))
              (dom/a (dom/props {:class "ghost small" :href "#/code"}) (dom/text "Code work"))
              (dom/div
                (dom/props {:class "topbar-end"})
                (when (pos? attention-count)
                  (dom/span (dom/props {:class "chip chip-attention"}) (dom/text attention-count " need you")))
                (dom/button
                  (dom/props {:type "button" :class "toggle" :aria-controls "manager" :aria-expanded (str (boolean open?))})
                  (dom/text (if open? "Hide manager" "Manager"))
                  (dom/On "click" (fn [_] (swap! !manager-open (fn [v] (not (if (nil? v) wide? v))))) nil))))
            (dom/div
              (dom/props {:class "subbar"})
              (Breadcrumb route)
              (dom/div
                (dom/props {:class "demo-controls" :role "group" :aria-label "Demo controls"})
                (dom/span (dom/props {:class "demo-label"}) (dom/text "Local workspace"))
                (when (and project (not (:live? project)))
                  (Action "Simulate update" nil {:action :advance :project-id (:id project)}
                          (not (advanceable? project)) "ghost small"))
                (when-not (some :live? (:projects state))
                  (Action "Reset demo" nil {:action :reset} false "ghost small"))))
            (when-some [storage-error (:storage-error state)]
              (dom/div (dom/props {:class "banner" :role "alert"})
                       (dom/text "Saving failed; current updates are only in memory. " storage-error)))
            (when error
              (dom/div
                (dom/props {:class "banner" :role "alert"})
                (dom/span (dom/text error))
                (dom/button
                  (dom/props {:type "button" :class "ghost small"})
                  (dom/text "Dismiss")
                  (dom/On "click" (fn [_] (reset! !error nil)) nil))))
            (dom/div
              (dom/props {:class "layout"})
              (dom/main
                (dom/props {:class "content"})
                (cond
                  (= :overview view) (Overview state)
                  (= :code view) (code-ui/Page code-state)
                  (= :project view) (ProjectPage project (:focus-lead? route))
                  (= :item view) (ItemPage project (:item route))
                  :else (NotFound)))
              (Manager state scope project open?))
            (dom/footer
              (dom/props {:class "footer"})
              (dom/span (dom/text "Electric v3 · server-owned state"))
              (dom/span (dom/text "Project leads run on this local server · lead notes accompany the next work cycle; other notes are not sent")))))))))

(defn electric-boot [ring-request]
  #?(:clj (e/boot-server {} Main (e/server ring-request))
     :cljs (e/boot-client {} Main (e/server (e/amb)))))
