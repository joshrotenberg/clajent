(ns clajent.internal.codex-metadata
  "Supported app-server metadata shapes; native filtering and adoption remain distinct.")

;; Version-aligned0.162.0 responses_metadata.rs RESERVED_METADATA_KEYS.
(def reserved-keys
  #{"guardian_credits_requested" "mcp_attribution" "installation_id" "x-codex-installation-id"
    "session_id" "thread_id" "agent_name" "turn_id"
    "window_id" "window_number" "context_window_id" "x-codex-window-id"
    "x-codex-turn-metadata" "x-codex-parent-thread-id" "x-openai-subagent" "request_kind"
    "compaction" "code_mode_tool_names" "tool_namespaces_info" "turn_started_at_unix_ms"
    "history_ingest_requested" "analytics_enabled" "forked_from_thread_id" "forked_from_ordinal_exclusive"
    "parent_thread_id" "parent_turn_id" "root_turn_id" "subagent_kind"
    "thread_source" "turn_trigger" "sandbox" "sandbox_mode"
    "auto_review_enabled" "node_repl_auto_review_required" "node_repl_disabled" "workspaces"})

;; These use separate reviewed-block/Guardian semantics in turn_metadata.rs.
;; They are additional client exclusions, not members of the native reserved list.
(def specialized-keys #{"misalignment_override" "parent_response_id"})

(defn client-metadata?
  "Plain literal string map with no native reserved or specialized control keys.
  Do not copy config-only ASCII/count/value limits onto this app-server field."
  [x]
  (and (map? x) (not (record? x))
       (every? (fn [[key value]]
                 (and (string? key) (string? value)
                      (not (contains? reserved-keys key))
                      (not (contains? specialized-keys key)))) x)))
