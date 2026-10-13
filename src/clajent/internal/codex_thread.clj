(ns clajent.internal.codex-thread
  "Typed thread creation on an owned ready connection. No turn or model generation."
  (:require [clajent.internal.codex-connection :as connection]
            [clajent.internal.codex-id :as id]
            [clajent.internal.data :as data]
            [clajent.internal.process :as process]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def ^:private fields
  {:cwd ["cwd" :path]
   :model ["model" :nonblank]
   :model-provider ["modelProvider" :nonblank]
   :approval-policy ["approvalPolicy" :approval]
   :approvals-reviewer ["approvalsReviewer" #{"user" "auto_review" "guardian_subagent"}]
   :sandbox ["sandbox" #{"read-only" "workspace-write" "danger-full-access"}]
   :ephemeral ["ephemeral" :boolean]
   :base-instructions ["baseInstructions" :text]
   :developer-instructions ["developerInstructions" :text]
   :config ["config" :config]
   :personality ["personality" #{"none" "friendly" "pragmatic"}]
   :service-name ["serviceName" :nonblank]
   :service-tier ["serviceTier" :nonblank]
   :session-start-source ["sessionStartSource" #{"startup" "clear"}]
   :thread-source ["threadSource" :nonblank]})

(defn- fail-input! [key reason]
  (throw (ex-info "Invalid or unsupported thread/start option"
                  {:kind :invalid-input :path [key] :reason reason})))

(defn- text? [x] (and (string? x) (not (str/includes? x "\u0000"))))
(defn- nonblank? [x] (and (text? x) (not (str/blank? x))))

(defn- approval? [x]
  (or (#{"untrusted" "on-request" "never"} x)
      (and (map? x) (= #{"granular"} (set (keys x)))
           (let [g (get x "granular")
                 required #{"sandbox_approval" "rules" "mcp_elicitations"}
                 allowed (into required ["request_permissions" "skill_approval"])]
             (and (map? g) (every? #(contains? g %) required)
                  (every? allowed (keys g)) (every? boolean? (vals g)))))))

(defn params
  "Pure mapping for the installed stable thread/start fields. Omit absent options;
  explicit nil and unsupported keys fail. JSON config retains native string keys."
  [options]
  (when-not (and (map? options) (not (record? options))) (fail-input! :options :not-a-map))
  (reduce-kv
   (fn [out key value]
     (let [[native type] (or (get fields key) (fail-input! key :unsupported-option))
           valid? (if (set? type) (contains? type value)
                      (case type
                        :nonblank (nonblank? value)
                        :text (text? value)
                        :path (and (nonblank? value) (.isAbsolute (io/file value)))
                        :boolean (boolean? value)
                        :config (and (map? value) (data/json-data? value))
                        :approval (approval? value)))]
       (when-not valid? (fail-input! key :invalid-value))
       (assoc out native value)))
   {} options))

(defn- project [connection-id reply]
  (let [observed (get-in reply [:result "thread" "id"])
        base {:request-id (:id reply) :native (:native reply)}]
    (case (:status reply)
      :ok (if (id/uuid-string? observed)
            (assoc base :status :created
                   :thread {:provider :codex :id observed :connection-id connection-id})
            (assoc base :status :failed
                   :error {:kind :protocol :transport :codex-app-server
                           :reason :invalid-thread-id :observed-id observed}))
      :rpc-error (assoc base :status :failed
                        :error {:kind :rpc :transport :codex-app-server :rpc-error (:error reply)})
      (assoc base :status :closed :error (:error reply)))))

(defn start!
  "Return separate write/reply/result promises. Created means a valid RPC thread ID,
  not turn completion or verified persistence. Timed deref never retries."
  [conn options]
  (let [wire (params options)
        {:keys [phase closed? connection-id]} (connection/snapshot conn)]
    (when (or closed? (not= phase :ready))
      (throw (ex-info "Thread creation requires a ready owned connection"
                      {:kind :invalid-input :reason :connection-not-ready})))
    (let [request (connection/request! conn "thread/start" wire)
          result (promise)]
      (process/daemon! (str "clajent-thread-start-" (:id request))
                       (fn []
                         (try (deliver result (project connection-id @(:reply request)))
                              (catch Throwable _
                                (deliver result {:status :failed :error {:kind :protocol
                                                                        :reason :thread-projection}})))))
      (assoc request :result result))))
