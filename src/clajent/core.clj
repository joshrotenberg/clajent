(ns clajent.core
  "Common CLI execution. Requests and results are plain data; handles own one turn.
  A conversation chains turns that resume one session."
  (:refer-clojure :exclude [run!])
  (:require [clajent.internal.request :as request]
            [clajent.internal.process :as process]))

(defn plan
  "Validate and inspect an invocation without launching or creating temp artifacts."
  ([request] (plan request {}))
  ([request execution-options] (request/plan request execution-options)))

(defn start!
  "Validate synchronously, then return a derefable turn. Callback delivery is bounded
  and asynchronous; inspect snapshot/result observer facts for loss or unresolved work.
  Timed deref limits waiting only; use cancel! to request cancellation."
  ([request] (start! request {}))
  ([request execution-options]
   (let [plan (plan request execution-options)]
     (process/start! request execution-options plan))))

(defn run!
  "Run one turn through the same execution path as start!, returning terminal data."
  ([request] (run! request {}))
  ([request execution-options] @(start! request execution-options)))

(defn snapshot
  "Return compact process/progress facts and live elapsed-ms; final views freeze."
  [handle]
  (process/snapshot handle))

(defn cancel!
  "Request a stop: SIGINT, a grace (:interrupt-grace-ms), then SIGTERM and SIGKILL.
  True for the first request; false if already stopping/finished."
  [handle] (process/cancel! handle))

(defn events
  "Read a turn's event log, during or after the turn, with or without :on-event.
  Returns {:events :next-cursor :closed? :dropped :truncated :limit :string-limit}:
  the logged events after cursor `after` (default 0), oldest first, each the
  :on-event map plus :cursor. The log keeps the last 256 events, counting the
  ones it drops, and cuts strings longer than 4096 characters, counting the
  events it cuts. Pass :next-cursor back to read only newer events; once
  :closed? is true no more are added."
  ([handle] (events handle 0))
  ([handle after] (process/events handle after)))

(def ^:private conversation-marker (Object.))

(defn conversation
  "Return a conversation: request without :prompt, and execution options, for
  turns that continue one native session. Each turn! resumes the session the
  previous turn's result reports, whatever its status; the first resumes
  request's :session, if any. start! and run! never resume implicitly; this is
  the opt-in. Validates the data now; each turn validates again as it starts."
  ([request] (conversation request {}))
  ([request execution-options]
   (when (and (map? request) (contains? request :prompt))
     (throw (ex-info "A conversation takes each turn's prompt in turn!; omit :prompt"
                     {:kind :invalid-input :path [:prompt]})))
   (request/validate-data (cond-> request (map? request) (assoc :prompt "conversation"))
                          execution-options)
   (atom {:request request :execution-options execution-options :turn nil}
         :meta {::conversation conversation-marker})))

(defn turn!
  "Start the conversation's next turn with prompt and return its handle (see
  start!). Throws :kind :turn-running while the previous turn has not finished
  and :kind :missing-session when it finished without a session to resume."
  [conversation prompt]
  (when-not (identical? conversation-marker (::conversation (meta conversation)))
    (throw (ex-info "Expected a conversation" {:kind :invalid-input})))
  (locking conversation
    (let [{:keys [request execution-options turn]} @conversation
          session (cond
                    (nil? turn) (:session request)
                    (not (realized? turn))
                    (throw (ex-info "The conversation's previous turn has not finished"
                                    {:kind :turn-running :run-id (:run-id (snapshot turn))}))
                    (:session @turn) (:session @turn)
                    :else
                    (throw (ex-info "The conversation's previous turn ended without a session"
                                    {:kind :missing-session :run-id (:run-id @turn)
                                     :status (:status @turn)})))
          handle (start! (cond-> (assoc request :prompt prompt) session (assoc :session session))
                         execution-options)]
      (swap! conversation assoc :turn handle)
      handle)))
