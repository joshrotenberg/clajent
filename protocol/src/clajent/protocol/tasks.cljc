(ns clajent.protocol.tasks
  "Tasks as data: their events, the fold that turns them into the :tasks part
   of the view, and the receipt. Loaded by the kernel and by clients, so both
   fold task events the same way.

   A task runs an assignment on a session to an end state: attempts (a turn,
   then an optional check), tool requests answered by its profile or its
   parent, and a final status."
  (:require
   [clajent.protocol.model :as model]
   [clajent.protocol.schema :as schema]))

(def finished-statuses #{:succeeded :failed :cancelled :timed-out :interrupted})
(def statuses (into #{:pending :running :needs-input} finished-statuses))

(defn finished? [task] (contains? finished-statuses (:status task)))

;; ---------------------------------------------------------------------------
;; Event contract
;; ---------------------------------------------------------------------------

(def task-id [:string {:min 1}])
(def request-id [:or :string :int])

(schema/register-events!
 {:task/created [:map [:task/id task-id] [:title :string] [:spec :map]]
  :task/started [:map [:task/id task-id] [:session/id :string]]
  :task/attempt-started [:map [:task/id task-id] [:attempt pos-int?] [:turn/id :string] [:prompt :string]]
  :task/attempt-finished [:map [:task/id task-id] [:attempt pos-int?]
                          [:turn [:map [:status :keyword] [:answer [:maybe :string]] [:error [:maybe :string]]]]]
  :task/check-finished [:map [:task/id task-id] [:attempt pos-int?]
                        [:check [:map [:status :keyword] [:exit-code [:maybe :int]]
                                 [:duration-ms :int] [:output :string]]]]
  :task/needs-input [:map [:task/id task-id] [:request-id request-id] [:turn/id :string]
                     [:tool [:maybe :string]] [:detail :string] [:deadline :int]]
  :task/approval [:map [:task/id task-id] [:request-id request-id] [:tool [:maybe :string]]
                  [:detail :string] [:decision [:enum :allow :deny]] [:by [:maybe :string]]]
  :task/finished [:map [:task/id task-id] [:status (into [:enum] finished-statuses)]
                  [:reason [:maybe :string]]]
  :task/resumed [:map [:task/id task-id] [:prompt :string]]
  :task/changes [:map [:task/id task-id]
                 [:changes [:map [:commits [:vector [:map [:sha :string] [:subject :string]]]]
                            [:diff-stat :string] [:files [:vector :string]]
                            [:untracked [:vector :string]] [:dirty :boolean]]]]
  :task/cleaned-up [:map [:task/id task-id] [:removed {:optional true} [:maybe :string]]]})

;; ---------------------------------------------------------------------------
;; Fold
;; ---------------------------------------------------------------------------

(defn- update-attempt [task n f]
  (update task :attempts (fn [as] (mapv #(if (= n (:n %)) (f %) %) as))))

(defn- settle [task]
  (if (finished? task)
    task
    (assoc task :status (if (seq (:pending task)) :needs-input :running))))

(defn- fold-task [task {:keys [event ts] :as e}]
  (-> (case event
        :task/started (assoc task :status :running :session/id (:session/id e))
        :task/attempt-started (-> task (assoc :status :running)
                                  (update :attempts conj {:n (:attempt e) :turn/id (:turn/id e) :prompt (:prompt e)}))
        :task/attempt-finished (update-attempt task (:attempt e) #(assoc % :turn (:turn e)))
        :task/check-finished (update-attempt task (:attempt e) #(assoc % :check (:check e)))
        :task/needs-input (-> task (assoc-in [:pending (:request-id e)]
                                             (select-keys e [:request-id :turn/id :tool :detail :deadline]))
                              settle)
        :task/approval (-> task (update :pending dissoc (:request-id e))
                           (update :approvals conj (select-keys e [:request-id :tool :detail :decision :by]))
                           settle)
        :task/finished (assoc task :status (:status e) :reason (:reason e) :finished ts :pending {})
        :task/resumed (assoc task :status :running :reason nil :finished nil)
        :task/changes (assoc task :changes (:changes e))
        :task/cleaned-up (assoc task :cleaned-up true :worktree-removed (some? (:removed e)))
        task)
      (assoc :updated ts)))

(defn apply-event
  "Fold one :task/* event into the view's :tasks."
  [view {:keys [event ts] :as e}]
  (let [id (:task/id e)]
    (if (= :task/created event)
      (assoc-in view [:tasks id] {:id id :title (:title e) :spec (:spec e) :status :pending
                                  :created ts :updated ts :attempts [] :approvals [] :pending {}})
      (if (get-in view [:tasks id])
        (update-in view [:tasks id] fold-task e)
        view))))

(model/register-reducer! :task apply-event)

;; ---------------------------------------------------------------------------
;; Receipt
;; ---------------------------------------------------------------------------

(defn receipt
  "What a parent needs to judge a finished task: status, the last answer,
   every attempt with its check, every tool decision and who made it."
  [task]
  (let [last-turn (:turn (peek (:attempts task)))]
    (-> (select-keys task [:id :title :status :reason :session/id :attempts :approvals :created :finished])
        (assoc :answer (:answer last-turn)
               :provider (get-in task [:spec :provider])
               :model (get-in task [:spec :model])
               :profile (get-in task [:spec :profile])
               :cwd (get-in task [:spec :cwd])
               :worktree (get-in task [:spec :worktree])
               :changes (:changes task)
               :duration-ms (when (:finished task) (- (:finished task) (:created task)))))))
