(ns clajent.codex
  "Codex exec/JSONL runner with typed exec-family options; app-server is separate."
  (:require [clajent.internal.codex-options :as codex-options]
            [clajent.internal.native :as native]))

(defn exec!
  "Native options: :prompt :cwd :model :resume :output-schema :sandbox
  :approval-policy :reasoning-effort :reasoning-summary :verbosity :web-search
  :timeout-ms :metadata. Reasoning/search controls map to native string config
  on fresh and resumed turns. Effort permits custom strings; model support is
  provider-owned. Omitted web-search preserves config; disabled is explicit.
  Native full-access permissions may promote cached search to live; settings
  request native config, without guaranteeing cache-only networking or exact
  values sent to a model.
  :profile, :oss, :local-provider, :add-dirs and :color are parent exec flags
  on fresh and resumed turns. Local-provider requires explicit oss true;
  profile conflicts with ignore-user-config true. Planning reads no profile
  or added directory; added roots do not override read-only sandboxing.
  :approve-for-me requests automatic review with on-request approvals and
  workspace-write through a parent flag on both paths. :full-auto is a
  sandbox-only workspace-write compatibility setting. Both reject contradictory
  explicit sandbox/bypass settings; automatic review also rejects approval never.
  :rollout-budget takes a typed limit/reminders/weights map on fresh/resumed
  turns. Native accounting can overshoot by one response; this is not a hard
  token or cost ceiling. Rollout-budget feature toggles conflict with that map.
  :config-overrides is an ordered raw string vector with bare dotted keys;
  native parses values. Duplicate/ancestor paths and overlap with owned common
  or selected typed settings fail before launch; entries are otherwise preserved.
  :fork-from selects an exact source UUID via exec fork and conflicts with resume.
  Completion requires a valid different observed child UUID; results preserve
  the child. Exec JSONL omits ancestry, so copied history is not verified here.
  Also supports exec-family image,
  feature, configuration-loading, persistence, worktree and thread controls; see
  docs/CODEX-OPTIONS.md. :resume requires a 36-character hyphenated UUID string,
  case-insensitive, without trimming or coercion. Successful completion requires
  matching observed thread.started identity; otherwise successful turns fail as
  protocol errors when identity is missing/mismatched. Results preserve the
  observed ID, never substitute the requested ID.
  This verifies completion, not cancellation before native effects. Host options:
  :binary, :on-event (receives native JSON maps with string keys) and
  :retain-events N (keep the first N item.completed/error events under :events).
  Returns native :terminal/:last-message/:thread-id plus exit metadata and lifecycle."
  ([options] (exec! options {}))
  ([options execution-options] (native/run! :codex options execution-options)))

(defn toml-string
  "s as a TOML basic string literal, quoted and escaped, for building a
  :config-overrides entry such as (str \"key=\" (toml-string value))."
  [s]
  (codex-options/config-string s))
