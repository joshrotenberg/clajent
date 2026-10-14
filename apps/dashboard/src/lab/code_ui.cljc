(ns lab.code-ui
  (:require [clojure.string :as str]
            [hyperfiddle.electric3 :as e]
            [hyperfiddle.electric-dom3 :as dom]
            [lab.code-format :as code-format]
            #?(:clj [lab.dashboard-state :as backend])))

(defn blank-draft [] {:id (str (random-uuid)) :title "" :acceptance "" :provider :codex :area :dashboard})
(defonce !draft (atom (blank-draft)))
(defonce !error (atom nil))
(def labels {:admitted "Preparing" :preparing "Preparing" :working "Worker is editing"
             :checking "Running checks" :reviewing "Independent review" :ready "Needs your decision"
             :changes-needed "Review requests changes" :accepted "Accepted candidate" :rejected "Rejected"
             :failed "Needs inspection" :interrupted "Interrupted; inspect before continuing" :unavailable "Unavailable"
             :acceptance-failed "Target changed; inspect before continuing" :acceptance-unknown "Acceptance outcome unknown"})

(e/defn Action [label command disabled?]
  (e/client
    (dom/button
      (dom/props {:type "button" :class "ghost" :disabled disabled?})
      (dom/text label)
      (e/for [[ack _] (dom/On-all "click" (fn [_] true))]
        (let [sent (e/snapshot command) result (e/server (backend/code-command! sent))]
          (when result
            (reset! !error (:error result))
            (when (and (:ok result) (= :code-submit (:action sent)))
              (swap! !draft (fn [draft]
                             (if (= (:id sent) (:id draft))
                               (if (= draft (dissoc sent :action)) (blank-draft)
                                   (assoc draft :id (str (random-uuid))))
                               draft))))
            (ack)))))))

(e/defn RecentWork [recent]
  (e/client
    (dom/section
      (dom/props {:class "block code-history" :aria-labelledby "recent-code-work"})
      (dom/h2 (dom/props {:id "recent-code-work"}) (dom/text "Recent work"))
      (dom/p (dom/props {:class "block-note"})
        (dom/text "Up to 10 retained submissions, newest first. The current task is shown separately."))
      (if (:error recent)
        (dom/p (dom/props {:class "block-note" :role "status"}) (dom/text (:error recent)))
        (if (seq (:rows recent))
          (dom/ul
            (e/for-by :id [row (:rows recent)]
              (dom/li
                (dom/div (dom/props {:class "block-head"})
                  (dom/span (dom/props {:class "code-identity"}) (dom/text "Submission " (:id row)))
                  (dom/span (dom/props {:class "chip"}) (dom/text (get labels (:status row) (name (:status row))))))
                (dom/p (dom/text (or (:message row) (:acceptance row) "No acceptance text retained.")))
                (dom/p (dom/props {:class "block-note"})
                  (dom/text "Created: " (or (:created-at row) "unknown") " · Finished: " (or (:finished-at row) "unknown")))
                (when (:candidate-commit row)
                  (dom/p (dom/props {:class "code-identity"}) (dom/text "Candidate " (:candidate-commit row))))))
          (dom/p (dom/props {:class "block-note"}) (dom/text "No prior retained submissions found."))))))))

(e/defn Page [state]
  (e/client
    (let [draft (e/watch !draft) error (e/watch !error) current (:current state)
          area (get-in state [:areas (:area draft)])]
      (dom/div
        (dom/props {:class "code-work"})
        (dom/div (dom/props {:class "page-head"})
          (dom/div
            (dom/p (dom/props {:class "eyebrow"}) (dom/text "Clajent · code work"))
            (dom/h1 (dom/text "Give Clajent a task"))
            (dom/p (dom/props {:class "page-description"})
              (dom/text "One worker, an independent review, and a decision backed by the actual changes and checks."))))
        (when (= :fixture (:mode state))
          (dom/p (dom/props {:class "banner" :role "status"})
            (dom/text "Fixture rehearsal · synthetic agents, real disposable Git changes and checks. No live provider calls.")))
        (when (= :disabled (:mode state))
          (dom/p (dom/props {:class "banner"})
            (dom/text "Live code work is disabled. A separately scoped trial is required before submission.")))
        (when error (dom/p (dom/props {:class "banner" :role "alert"}) (dom/text error)))
        (dom/section
          (dom/props {:class "block code-form"})
          (dom/h2 (dom/text "New task"))
          (dom/label (dom/props {:for "code-title"}) (dom/text "Title"))
          (dom/input
            (dom/props {:id "code-title" :value (:title draft) :maxlength 120 :placeholder "One small, reviewable improvement"})
            (dom/On "input" (fn [event] (swap! !draft assoc :title (.. event -target -value))) nil))
          (dom/label (dom/props {:for "code-acceptance"}) (dom/text "What should be true when it is done?"))
          (dom/textarea
            (dom/props {:id "code-acceptance" :value (:acceptance draft) :maxlength 2000 :rows 4})
            (dom/On "input" (fn [event] (swap! !draft assoc :acceptance (.. event -target -value))) nil))
          (dom/div (dom/props {:class "code-choices"})
            (dom/label (dom/text "Area ")
              (dom/select
                (dom/props {:aria-label "Task area" :value (name (:area draft))})
                (e/for-by first [[key value] (sort-by first (:areas state))]
                  (dom/option (dom/props {:value (name key)}) (dom/text (:label value))))
                (dom/On "change" (fn [event] (swap! !draft assoc :area (keyword (.. event -target -value)))) nil)))
            (dom/label (dom/text "Worker ")
              (dom/select
                (dom/props {:aria-label "Worker provider" :value (name (:provider draft))})
                (dom/option (dom/props {:value "codex"}) (dom/text "Codex"))
                (dom/option (dom/props {:value "claude"}) (dom/text "Claude"))
                (dom/On "change" (fn [event] (swap! !draft assoc :provider (keyword (.. event -target -value)))) nil))))
          (dom/p (dom/props {:class "block-note"})
            (dom/text "Scope: " (str/join ", " (:allowed-paths area)) ". Checks: " (str/join ", " (map str (:checks area))) "."))
          (dom/p (dom/props {:class "block-note"})
            (dom/text "At most one worker call (10 minutes) and one " (if (= :codex (:provider draft)) "Claude" "Codex")
                      " review (5 minutes), plus the listed checks. Acceptance records a candidate; merge and restart happen separately."))
          (Action (if (= :fixture (:mode state)) "Submit fixture task" "Submit task")
                  (assoc draft :action :code-submit)
                  (or (not (:can-submit? state)) (str/blank? (:title draft)) (str/blank? (:acceptance draft)))))
        (when current
          (dom/section
            (dom/props {:class "block code-result" :aria-live "polite"})
            (dom/div (dom/props {:class "block-head"})
              (dom/h2 (dom/text (:title current)))
              (dom/span (dom/props {:class "chip"}) (dom/text (get labels (:status current) (name (or (:status current) :unknown))))))
            (dom/p (dom/text (:acceptance current)))
            (when (:worker-summary current) (dom/p (dom/text (:worker-summary current))))
            (when (:error current) (dom/p (dom/props {:class "banner"}) (dom/text (:error current))))
            (dom/div (dom/props {:class "code-choices"})
              (Action "Stop task" {:action :code-stop :id (:id current)} (or (not (:busy? state)) (:stop-requested? current)))
              (Action "Accept candidate" {:action :code-accept :id (:id current)} (not (:can-accept? current)))
              (Action "Reject candidate" {:action :code-reject :id (:id current)} (not (:can-reject? current))))
            (when (:stop-requested? current)
              (dom/p (dom/props {:class "block-note"}) (dom/text "Stop requested. Owned agent cancellation is requested; checks finish within their existing bounds. No later stage starts.")))
            (when-let [accepted (:accepted current)]
              (dom/p (dom/text "Accepted " (:commit accepted) ". The running version has not changed.")))
            (e/for-by :role [call (:calls current)]
              (dom/p (dom/props {:class "block-note"})
                (dom/text (code-format/call-label call))))
            (when-let [candidate (:candidate current)]
              (when (:tree candidate)
                (dom/p (dom/props {:class "code-identity"}) (dom/text "Base " (:base candidate) " · Tree " (:tree candidate)))))
            (when (seq (:diff current))
              (dom/details (dom/props {:open true})
                (dom/summary (dom/text "Actual changes"))
                (dom/pre (dom/props {:class "code-evidence"}) (dom/text (:diff current)))
                (when (:diff-truncated? current) (dom/p (dom/text "Preview clipped; inspect the full retained diff before deciding.")))))
            (dom/h3 (dom/text "Caller-run checks"))
            (if (seq (:checks current))
              (e/for-by :name [check (:checks current)]
                (dom/details
                  (dom/summary (dom/text (str (:name check)) " · " (name (:status check)) " · exit " (:exit check)))
                  (dom/p (dom/props {:class "code-identity"}) (dom/text (str/join " " (:argv check))))
                  (dom/pre (dom/props {:class "code-evidence"}) (dom/text (:log-tail check)))))
              (dom/p (dom/props {:class "block-note"}) (dom/text "No completed check evidence yet.")))
            (when-let [review (:review current)]
              (dom/h3 (dom/text "Independent review · " (:verdict review)))
              (dom/p (dom/text (:summary review)))
              (e/for-by identity [finding (:findings review)] (dom/p (dom/text finding))))
            (dom/p (dom/props {:class "code-identity"}) (dom/text "Retained work: " (:directory current)))))
        (RecentWork (:recent-work state))))))
