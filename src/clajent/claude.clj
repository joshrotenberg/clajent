(ns clajent.claude
  "Claude print-mode runner with text stdin and stream-json output."
  (:require [clajent.internal.native :as native]))

(defn query!
  "Run a Claude print turn. Required options: :prompt and absolute :cwd.
  Shared settings: :model :resume :json-schema :timeout-ms :metadata.
  Claude settings cover prompts, tools/permissions, sessions, agents, MCP,
  settings/plugins, budgets, stream events and debugging; see docs/CLAUDE-OPTIONS.md.
  Unknown, conflicting and unsupported transport options fail before launch.
  Optional host options: :binary and :on-event (native JSON maps with string keys).
  Caller wait interruption restores the flag/rethrows unchanged, without cancelling
  native work. Use common start! to retain a handle for explicit collection/cancel.
  Returns native :result/:terminal plus exit metadata and lifecycle outcome."
  ([options] (query! options {}))
  ([options execution-options] (native/run! :claude options execution-options)))
