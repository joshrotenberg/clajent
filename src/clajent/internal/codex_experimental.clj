(ns clajent.internal.codex-experimental
  "Source-aligned experimental usage detection for the supported managed text request.")

;; 0.162.0 ExperimentalApi checks declaration order; Option::Some includes empty data.
(def ^:private before-approval
  [[:responsesapi-client-metadata "responsesapiClientMetadata"]
   [:additional-context "additionalContext"]
   [:environments "environments"]
   [:runtime-workspace-roots "runtimeWorkspaceRoots"]])
(def ^:private after-approval
  [[:permissions "permissions"] [:collaboration-mode "collaborationMode"]
   [:multi-agent-mode "multiAgentMode"] [:cyber-access-program "cyberAccessProgram"]])

(defn- direct-feature [wire fields]
  (some (fn [[key native]]
          (when (some? (get wire native))
            {:path [key] :feature (str "turn/start." native)})) fields))

(defn turn-feature
  "First native feature marker in validated turn/start params. Null/omission are
  stable; literal outputSchema content is not interpreted as protocol settings."
  [wire]
  (or (direct-feature wire before-approval)
      (when (and (map? (get wire "approvalPolicy"))
                 (contains? (get wire "approvalPolicy") "granular"))
        {:path [:approval-policy] :feature "askForApproval.granular"})
      (direct-feature wire after-approval)))

(defn validate-turn-state!
  "Pure source-aligned experimental gate. Stable requests retain existing no-op behavior;
  callers own locking/admission and must recheck before a write. No capability mutation."
  [state feature]
  (when feature
    (when (or (:closed? state) (not= :ready (:phase state)))
      (throw (ex-info "Turn connection is not ready" {:kind :invalid-input :reason :connection-not-ready})))
    (when-not (true? (:experimental-api? state))
      (throw (ex-info "Experimental turn setting requires explicit capability"
                      (merge {:kind :invalid-input :transport :codex-app-server :reason :experimental-api-required} feature))))))
