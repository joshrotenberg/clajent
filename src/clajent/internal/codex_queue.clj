(ns clajent.internal.codex-queue
  "Experimental owned queue receipts/pages. Neither establishes model delivery."
  (:require [clajent.internal.codex-connection :as connection]
            [clajent.internal.codex-id :as id]
            [clajent.internal.process :as process]
            [clojure.string :as str]))

(defn- reject! [reason]
  (throw (ex-info "Invalid queue submission" {:kind :invalid-input :reason reason})))
(defn- nonblank? [x]
  (and (string? x) (not (str/blank? x)) (not (str/includes? x "\u0000"))))

(defn params
  "Text-only subset. The caller supplies its message ID; no generated retry key."
  [thread-id message-id text]
  (when-not (id/uuid-string? thread-id) (reject! :thread-id))
  (when-not (nonblank? message-id) (reject! :client-message-id))
  (when-not (nonblank? text) (reject! :text))
  {"threadId" thread-id "clientUserMessageId" message-id
   "input" [{"type" "text" "text" text "text_elements" []}]})

(defn list-params
  "One explicit page. Preserve opaque cursor and nullable uint32 limit; omitted
  options preserve native defaults. No automatic pagination or cursor trimming."
  [thread-id options]
  (when-not (id/uuid-string? thread-id) (reject! :thread-id))
  (when-not (and (map? options) (not (record? options))) (reject! :list-options))
  (reduce-kv
   (fn [wire key value]
     (case key
       :cursor (do (when-not (or (nil? value)
                                (and (string? value) (not (str/includes? value "\u0000"))))
                     (reject! :cursor))
                   (assoc wire "cursor" value))
       :limit (do (when-not (or (nil? value) (and (integer? value) (<= 0 value 4294967295)))
                    (reject! :limit))
                  (assoc wire "limit" value))
       (reject! :unsupported-list-option)))
   {"threadId" thread-id} options))

(defn delete-params
  "Remove one opaque submission ID; no UUID coercion or caller-message-ID alias."
  [thread-id submission-id]
  (when-not (id/uuid-string? thread-id) (reject! :thread-id))
  (when-not (nonblank? submission-id) (reject! :submission-id))
  {"threadId" thread-id "queuedSubmissionId" submission-id})

(defn update-params
  "Replace one queued input with literal text; retain its opaque native ID."
  [thread-id submission-id text]
  (let [wire (delete-params thread-id submission-id)]
    (when-not (nonblank? text) (reject! :text))
    (assoc wire "input" [{"type" "text" "text" text "text_elements" []}])))

(defn reorder-params
  "Preserve an explicit ordered vector. Shape does not establish native validity,
  uniqueness or completeness; no deduplication or implicit queue refresh."
  [thread-id submission-ids]
  (when-not (id/uuid-string? thread-id) (reject! :thread-id))
  (when-not (and (vector? submission-ids) (every? nonblank? submission-ids))
    (reject! :submission-ids))
  {"threadId" thread-id "queuedSubmissionIds" submission-ids})

(defn start-params
  "Optional native queue selection: preserve omission and explicit null."
  [thread-id options]
  (when-not (id/uuid-string? thread-id) (reject! :thread-id))
  (when-not (and (map? options) (not (record? options))) (reject! :start-options))
  (reduce-kv (fn [wire key value]
               (when-not (= :submission-id key) (reject! :unsupported-start-option))
               (when-not (or (nil? value) (nonblank? value)) (reject! :submission-id))
               (assoc wire "queuedSubmissionId" value))
             {"threadId" thread-id} options))

(defn require-ready!
  "Shared internal endpoint guard. Caller holds the connection lock."
  [conn thread]
  (when-not (and (= :codex-app-server (:transport conn))
                 (= :codex (:provider thread)) (id/uuid-string? (:id thread))
                 (= (:connection-id @(:state conn)) (:connection-id thread)))
    (reject! :wrong-connection))
  (let [s @(:state conn)]
    (when (or (:closed? s) (not= :ready (:phase s))) (reject! :connection-not-ready))
    (when-not (:experimental-api? s) (reject! :experimental-api-required))))

(defn- project [thread message-id reply]
  (let [base {:thread thread :client-message-id message-id
              :request-id (:id reply) :native (:native reply)}
        submission (get-in reply [:result "queuedSubmission"])]
    (case (:status reply)
      :ok (if (and (map? submission) (nonblank? (get submission "id"))
                   (= message-id (get submission "clientUserMessageId"))
                   (vector? (get submission "input")))
            (assoc base :status :queued :submission-id (get submission "id"))
            (assoc base :status :failed
                   :error {:kind :protocol :reason :invalid-queue-reply}))
      :rpc-error (assoc base :status :failed
                        :error {:kind :rpc :rpc-error (:error reply)})
      (assoc base :status :closed :error (:error reply)))))

(defn add!
  "Submit to this owned endpoint with explicit experimental opt-in. Separate
  written/reply/result promises; :queued means selected RPC evidence only. No
  automatic start, steering, retry, cross-process routing or delivery claim."
  [conn thread message-id text]
  (let [wire (params (:id thread) message-id text)]
    (locking (:lock conn) (require-ready! conn thread))
    (let [request (connection/request! conn "thread/queue/add" wire #(require-ready! conn thread))
          result (promise)]
      (process/daemon! (str "clajent-queue-add-" (:id request))
                       (fn []
                         (try (deliver result (project thread message-id @(:reply request)))
                              (catch Throwable _
                                (deliver result {:status :failed
                                                 :error {:kind :protocol :reason :queue-projection}})))))
      (assoc request :result result))))

(defn- submission? [x]
  ;; Selected fields only: retain unknown metadata and all raw input variants.
  (and (map? x) (nonblank? (get x "id"))
       (string? (get x "clientUserMessageId")) (vector? (get x "input"))))

(defn- list-project [thread reply]
  (let [base {:thread thread :request-id (:id reply) :native (:native reply)}
        r (:result reply) data (get r "data") cursor (get r "nextCursor")]
    (case (:status reply)
      :ok (if (and (map? r) (vector? data) (every? submission? data)
                   (or (not (contains? r "nextCursor")) (nil? cursor) (string? cursor)))
            (cond-> (assoc base :status :listed :submissions data)
              (contains? r "nextCursor") (assoc :next-cursor cursor))
            (assoc base :status :failed :error {:kind :protocol :reason :invalid-queue-list-reply}))
      :rpc-error (assoc base :status :failed :error {:kind :rpc :rpc-error (:error reply)})
      (assoc base :status :closed :error (:error reply)))))

(defn list!
  "Read one queue page on the opted-in owned endpoint. RPC evidence is a point in
  time, not a synchronized queue mirror, delivery or completion. No automatic
  refresh/pagination. Queue-change hints stay in the caller message stream."
  ([conn thread] (list! conn thread {}))
  ([conn thread options]
   (let [wire (list-params (:id thread) options)]
     (locking (:lock conn) (require-ready! conn thread))
     (let [request (connection/request! conn "thread/queue/list" wire #(require-ready! conn thread))
           result (promise)]
       (process/daemon! (str "clajent-queue-list-" (:id request))
                        (fn []
                          (try (deliver result (list-project thread @(:reply request)))
                               (catch Throwable _
                                 (deliver result {:status :failed
                                                  :error {:kind :protocol :reason :queue-list-projection}})))))
       (assoc request :result result)))))

(defn- delete-project [thread submission-id reply]
  (let [base {:thread thread :submission-id submission-id
              :request-id (:id reply) :native (:native reply)}
        r (:result reply)]
    (case (:status reply)
      :ok (if (and (map? r) (boolean? (get r "deleted")))
            (assoc base :status :acknowledged :deleted? (get r "deleted"))
            (assoc base :status :failed :error {:kind :protocol :reason :invalid-queue-delete-reply}))
      :rpc-error (assoc base :status :failed :error {:kind :rpc :rpc-error (:error reply)})
      (assoc base :status :closed :error (:error reply)))))

(defn delete!
  "Explicit removal of one queued submission on the opted-in owned endpoint.
  Acknowledgment retains native deleted true/false; it does not cancel an active
  turn, prove nonconsumption or terminate tools. No retry or interrupt fallback."
  [conn thread submission-id]
  (let [wire (delete-params (:id thread) submission-id)]
    (locking (:lock conn) (require-ready! conn thread))
    (let [request (connection/request! conn "thread/queue/delete" wire #(require-ready! conn thread))
          result (promise)]
      (process/daemon! (str "clajent-queue-delete-" (:id request))
                       (fn []
                         (try (deliver result (delete-project thread submission-id @(:reply request)))
                              (catch Throwable _
                                (deliver result {:status :failed
                                                 :error {:kind :protocol :reason :queue-delete-projection}})))))
      (assoc request :result result))))

(defn- update-project [thread submission-id reply]
  (let [base {:thread thread :submission-id submission-id
              :request-id (:id reply) :native (:native reply)}
        submission (get-in reply [:result "queuedSubmission"])]
    (case (:status reply)
      :ok (if (and (submission? submission) (= submission-id (get submission "id")))
            (assoc base :status :updated :submission submission)
            (assoc base :status :failed :error {:kind :protocol :reason :invalid-queue-update-reply}))
      :rpc-error (assoc base :status :failed :error {:kind :rpc :rpc-error (:error reply)})
      (assoc base :status :closed :error (:error reply)))))

(defn update!
  "Explicit text replacement of one queued submission on the opted-in endpoint.
  Selected receipt evidence is not active-turn steering, consumption or delivery.
  No input-equality claim, automatic retry, add/start or steer fallback."
  [conn thread submission-id text]
  (let [wire (update-params (:id thread) submission-id text)]
    (locking (:lock conn) (require-ready! conn thread))
    (let [request (connection/request! conn "thread/queue/update" wire #(require-ready! conn thread))
          result (promise)]
      (process/daemon! (str "clajent-queue-update-" (:id request))
                       (fn []
                         (try (deliver result (update-project thread submission-id @(:reply request)))
                              (catch Throwable _
                                (deliver result {:status :failed
                                                 :error {:kind :protocol :reason :queue-update-projection}})))))
      (assoc request :result result))))

(defn- reorder-project [thread submission-ids reply]
  (let [base {:thread thread :submission-ids submission-ids
              :request-id (:id reply) :native (:native reply)}]
    (case (:status reply)
      :ok (if (map? (:result reply))
            (assoc base :status :acknowledged)
            (assoc base :status :failed :error {:kind :protocol :reason :invalid-queue-reorder-reply}))
      :rpc-error (assoc base :status :failed :error {:kind :rpc :rpc-error (:error reply)})
      (assoc base :status :closed :error (:error reply)))))

(defn reorder!
  "Explicit queue ordering request on the opted-in owned endpoint. Acknowledgment
  retains requested IDs as intent, not observed order, consumption or turn start.
  No automatic list, queue mirror, deduplication, retry or mutation fallback."
  [conn thread submission-ids]
  (let [wire (reorder-params (:id thread) submission-ids)]
    (locking (:lock conn) (require-ready! conn thread))
    (let [request (connection/request! conn "thread/queue/reorder" wire #(require-ready! conn thread))
          result (promise)]
      (process/daemon! (str "clajent-queue-reorder-" (:id request))
                       (fn []
                         (try (deliver result (reorder-project thread submission-ids @(:reply request)))
                              (catch Throwable _
                                (deliver result {:status :failed
                                                 :error {:kind :protocol :reason :queue-reorder-projection}})))))
      (assoc request :result result))))
