(ns clajent.protocol.tasks
  "Tasks as data: the fold that turns :task/* events into the :tasks part of
   the view, and the receipt. Loaded by the kernel and by clients, so both
   fold task events the same way. Needs nothing beyond Clojure; the event
   schemas live in clajent.protocol.schema.tasks, which clients do not load.

   A task runs an assignment on a session to an end state: attempts (a turn,
   then an optional check), tool requests answered by its profile or its
   parent, and a final status."
  (:require
   [clajent.protocol.model :as model]))

(def finished-statuses #{:succeeded :failed :cancelled :timed-out :interrupted})
(def statuses (into #{:pending :running :needs-input} finished-statuses))

(defn finished? [task] (contains? finished-statuses (:status task)))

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
