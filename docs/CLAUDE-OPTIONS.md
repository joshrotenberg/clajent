# Claude print-runner options

Clajent exposes Claude's print-compatible runner settings through
`clajent.claude/query!` and through `:provider-options` on common requests.
The transport stays fixed: one process per invocation, a text prompt on stdin,
`--print --output-format stream-json --verbose`, and the same event parser and
terminal-result projection for blocking and asynchronous execution.

This reference covers the supported option map, not every Claude command or
interactive mode. Codex options are documented separately in
[CODEX-OPTIONS.md](CODEX-OPTIONS.md). Effort, system prompts,
permissions, and other Claude controls are provider-specific; they are not new
top-level fields in the common request.

## Evidence and limits

The mappings were checked against installed **Claude Code 2.1.296** help and
relevant option declarations in its installed executable, with these read-only
wrapper references:

- Rust `claude-wrapper`: `c65e12ac14df95a0aa1b381ab8b19ecb9ef541b8`.
- Elixir `claude_wrapper_ex`: `150c1502d7533b9f314968f7d71ab22199d7a363`.

The new parameters are checked with request/planning tests and synthetic CLI
fixtures on JVM Clojure and Babashka. They have **not** each been exercised with
live provider calls; the opt-in live checks are described in
[LIVE-TESTS.md](LIVE-TESTS.md). A valid plan does not establish account access,
model support, file existence, plugin behavior, permission outcomes, or successful
execution of a native feature.

The wrappers are mapping references, not sources of defaults to copy blindly.
For example, current native permission mode `manual` is accepted and the older
wrapper spelling `default` is rejected. Clajent keeps strict unknown-key/type/
conflict errors, text stdin, nullable accounting, and explicit JSON null handling.

## Continuation after background tasks

When a turn starts a background Bash task (`run_in_background`) and ends before
it finishes, print mode emits a root `result`, then keeps the same invocation
open. When the task finishes it emits `system` `task_notification` and a new
`system` `init`, runs more turns, and emits another root `result`. A capture
from Claude Code 2.1.312 showed:

- `result_index` counts the results (0, 1, ...) and the later result has
  `origin` `{"kind": "task-notification" ...}`.
- `usage`, `num_turns`, `duration_ms`, and `model_usage_since_last_result`
  cover only that result's segment.
- `total_cost_usd`, `modelUsage`, and `duration_api_ms` are cumulative for the
  invocation.

Clajent accepts a later root `result` only when at least one other root event
came after the previous one. The last result is terminal: it gives `:text`,
`:status`, structured output, and `:cost-usd`. Common `:usage` sums each count
that every root result reports; a count any result leaves out is unknown and
omitted, and a result with no `usage` makes `:usage` nil. Earlier results stay, unchanged, in
`:native :intermediate-results`, and each one must have valid accounting. Two
root results with no event between them are still a `:protocol` error.

Background tasks can be turned off for a run with
`CLAUDE_CODE_DISABLE_BACKGROUND_TASKS=1`. With it set, Bash has no
`run_in_background` parameter and the invocation emits one result. Clajent has
no `:env` option, but the variable takes effect through settings:
`:settings {"env" {"CLAUDE_CODE_DISABLE_BACKGROUND_TASKS" "1"}}`. Both the
environment variable and the settings route were checked live with 2.1.312. The
`work-issue` recipe passes it this way.

## Native and common calls

Native calls use a flat map. These forms launch a real turn when evaluated:

```clojure
(require '[clajent.claude :as claude])

(claude/query!
 {:prompt "Explain this arithmetic in one sentence: 100 * (1 - 20 / 100)."
  :cwd "/absolute/existing/disposable-directory"
  :timeout-ms 120000
  :tools []
  :permission-mode "dontAsk"
  :effort "low"
  :append-system-prompt "Keep the answer concise. Do not use tools."
  :max-turns 3})
```

Common requests put the same native controls under `:provider-options`; use
`plan` to inspect them without launching:

```clojure
(require '[clajent.core :as agent])

(def request
  {:provider :claude
   :prompt "Explain this arithmetic in one sentence: 100 * (1 - 20 / 100)."
   :cwd "/absolute/existing/disposable-directory"
   :timeout-ms 120000
   :provider-options
   {:tools [] :permission-mode "dontAsk" :effort "low"
    :append-system-prompt "Keep the answer concise. Do not use tools."
    :max-turns 3}})

(agent/plan request)
;; (def turn (agent/start! request))
;; (agent/snapshot turn)
;; (deref turn 20 ::waiting)
```

Both interfaces accept optional host settings as a separate second map:
`{:binary "/absolute/path/to/claude" :on-event callback}`. Native callbacks
receive native string-keyed event maps; common callbacks receive the normalized
envelope with the original event in `:native`. There is no `:env`, `:inherit-env`,
or arbitrary argv option. The subprocess inherits the host environment normally.

That includes `CLAUDECODE` and `CLAUDE_CODE_ENTRYPOINT` when the host itself runs
inside Claude Code, as recipes do. Clajent passes them through. Two print-mode
runs with 2.1.312 and `haiku`, one with both variables and one without, showed
no difference: the same hooks ran, hook commands saw `CLAUDECODE=1` and
`CLAUDE_CODE_ENTRYPOINT=sdk-cli` in both runs because `claude` sets them for its
own children, both sessions were stored under `~/.claude/projects/`, and
neither run was refused or treated as a nested session.

## Shared fields and structured data

| Field | Type and placement | Meaning |
| --- | --- | --- |
| `:prompt` | Required nonblank string | Sent as text stdin, including multiline/Unicode/leading-flag text |
| `:cwd` | Required absolute existing directory | Process launch directory; no discovery |
| `:model` | Optional native model string | Omit to use the provider default |
| `:timeout-ms` | Optional positive integer | Invocation deadline; unrelated to model turn/token/budget controls |
| `:metadata` | Optional plain EDN map | Caller data, never sent to provider |
| `:resume` | Native flat map only, nonblank ID string | Exactly targeted native conversation |
| `:session` | Common request only | `{:provider :claude :id "native-id"}`, translated to exact resume |
| `:json-schema` | Native flat map only | JSON-compatible schema object or boolean |
| `:output-schema` | Common request only | Same schema data, translated to `--json-schema JSON` |

Optional keys must be omitted rather than set to nil. Native enums use strings.
JSON objects use **string keys**, arrays use vectors, and values must be
JSON-compatible. Clajent encodes schema/settings/agents/MCP maps to JSON; it does
not implement their full native schemas. JSON text/file strings for settings,
agents, and MCP config are passed through for the CLI to interpret.

String options reject NUL characters. Ordinary scalar/path strings must be
nonblank; inline system/subagent prompt text can be empty. Integer caps fit a
signed 64-bit value. Tool names cannot contain whitespace or commas or start
with `-`; permission patterns may contain spaces but reject control characters
and a leading `-`. Collection options use vectors, not arbitrary lazy sequences.
Empty collections generally emit no flags, except `:tools []` and empty setting
sources, which have the explicit meanings below. Native file contents and file
existence are not validated by `plan`.

Structured output remains separate from final text. A present `:data nil` means
JSON null, while missing `:data` means no decoded output. Schema submission and
decoding are not independent JSON Schema validation; configured `work/check`
functions provide separate local checks.

## Prompt, model, and budgets

| Provider option | Type | Native mapping / behavior |
| --- | --- | --- |
| `:system-prompt` | String | `--system-prompt TEXT`, replaces default prompt |
| `:append-system-prompt` | String | `--append-system-prompt TEXT` |
| `:system-prompt-file` | Path string | Hidden `--system-prompt-file PATH` |
| `:append-system-prompt-file` | Path string | Hidden `--append-system-prompt-file PATH` |
| `:append-subagent-system-prompt` | String | Hidden `--append-subagent-system-prompt TEXT` |
| `:append-subagent-system-prompt-file` | Path string | Hidden `--append-subagent-system-prompt-file PATH` |
| `:system-prompt-snapshot` | `"on"`, `"off"` | Native prompt recording/reuse control |
| `:effort` | `"low"`, `"medium"`, `"high"`, `"xhigh"`, `"max"` | `--effort VALUE`; model support remains native |
| `:advisor` | Model string | Hidden `--advisor MODEL`; native advisor/model compatibility remains native |
| `:fallback-model` | String | `--fallback-model VALUE`; native comma-separated fallback sequence |
| `:max-turns` | Positive integer ≤ 9,007,199,254,740,991 | Hidden print-mode `--max-turns N` |
| `:max-thinking-tokens` | Nonnegative integer ≤ 9,007,199,254,740,991 | Hidden legacy `--max-thinking-tokens N`; zero requests disabled legacy budget |
| `:max-budget-usd` | Finite positive JSON number representable by the CLI | `--max-budget-usd AMOUNT`; ratios are rejected |
| `:autocompact` | Integer token count, `"auto"`, or string with `k`/`m` suffix | `--autocompact VALUE`; explicit window bounds 100,000–1,000,000 tokens |

Inline and file variants of the ordinary system and appended system prompts may
be supplied together: native Claude combines them. Clajent does not read prompt
files while planning. The two **subagent** prompt variants are mutually exclusive.
Relative native file paths are interpreted by the provider from its execution
context; only the common `:cwd` must be absolute.

Native system-prompt snapshots default to on where the feature is enabled. Later
resume calls can keep the original recorded system prompt despite new inline or
file text until compaction. Use explicit `:system-prompt-snapshot "off"` when
you intend fresh native prompt rendering, subject to native feature support.
Claude integer counters are bounded by the native JavaScript safe-integer range
to avoid silently rounded values. The host `:timeout-ms` retains its separate
signed 64-bit integer bound.

The legacy thinking budget can be affected by the inherited
`MAX_THINKING_TOKENS` environment variable. Clajent adds no environment override.

Autocompact accepts examples such as `200000`, `"100k"`, `"1M"`, or `"0.5m"`;
suffix matching is case-insensitive. Bare numeric strings and small integers such
as `200` are rejected to avoid native shorthand ambiguity. Values are passed in
their requested form after range validation.

Clajent does not add retry or automatic model/provider fallback. Supplying
`:fallback-model` explicitly asks the Claude CLI to use its own fallback behavior.

## Tools, permissions, and native integrations

| Provider option | Type | Native mapping / behavior |
| --- | --- | --- |
| `:tools` | Vector of tool names | `--tools ...`; `[]` explicitly disables all tools, `"default"` can be a vector element |
| `:allowed-tools` | Vector of native pattern strings | Repeated `--allowed-tools PATTERN`; patterns remain complete argv values |
| `:disallowed-tools` | Vector of native pattern strings | Repeated `--disallowed-tools PATTERN` |
| `:permission-mode` | `"acceptEdits"`, `"auto"`, `"bypassPermissions"`, `"manual"`, `"dontAsk"`, `"plan"` | Native permission mode |
| `:permission-prompts` | `"host"`, `"none"` | `--permission-prompts VALUE`; none denies requests that would prompt |
| `:permission-prompt-tool` | Native tool string other than `"stdio"` | Hidden `--permission-prompt-tool TOOL`; external MCP permission tool |
| `:dangerously-skip-permissions` | Boolean | True emits native bypass flag |
| `:allow-dangerously-skip-permissions` | Boolean | True enables native bypass selection without activating it alone |
| `:restricted` | Boolean | True emits native restricted-mode flag |
| `:add-dir` | Path string or vector of paths | Repeated `--add-dir PATH`; separate from cwd |
| `:mcp-config` | String or vector of strings/maps | Repeated `--mcp-config JSON-OR-FILE`; map values encoded as JSON |
| `:strict-mcp-config` | Boolean | True uses only explicitly supplied native MCP configs |
| `:chrome` | Boolean | True → `--chrome`; false → `--no-chrome` |

Tool permission patterns may contain spaces and parentheses, for example
`["Read" "Bash(git diff *)" "mcp__review__*"]`. Clajent does not implement a
tool-permission policy engine or claim these rules make arbitrary work safe.
`restricted` conflicts with `:dangerously-skip-permissions true` or permission
mode `"bypassPermissions"`. Permission prompts set to none
conflict with a configured permission prompt tool, which native Claude would
otherwise ignore. The value `"stdio"` requires a bidirectional permission-control
protocol that this runner does not implement.

Chrome, MCP, plugin, worktree, and file-resource settings can cause native
connections, processes, downloads, or filesystem changes when an invocation
actually runs. Planning only exposes the requested invocation; it does not
initialize those integrations. Their behavior has not been live-tested.

## Settings, agents, resources, and presets

| Provider option | Type | Native mapping / behavior |
| --- | --- | --- |
| `:settings` | JSON-compatible map or string | `--settings JSON-OR-FILE` |
| `:setting-sources` | Comma-separated string, including `""`, or vector of `"user"`, `"project"`, `"local"` | `--setting-sources SOURCES`; empty string/vector selects no sources |
| `:hermetic` | `true`, `false`, `"full"`, `"project"` | Clajent preset over three native options; no `--hermetic` flag |
| `:agent` | Name string | `--agent NAME` |
| `:agents` | JSON-compatible map or JSON/file string | `--agents VALUE` |
| `:agents-json` | JSON/file string | Wrapper-compatible alias for agents; cannot be combined with `:agents` |
| `:files` | Vector of strings | Repeated `--file file_id:relative_path`; native downloadable resources |
| `:plugin-dirs` | Vector of path strings | Repeated `--plugin-dir PATH`; native directory/zip/plugin folder |
| `:plugin-urls` | Vector of URL strings | Repeated `--plugin-url URL` |
| `:betas` | String or vector of strings | Repeated `--betas VALUE`; native API-key beta headers |
| `:bare` | Boolean | True → `--bare` |
| `:safe-mode` | Boolean | True → `--safe-mode` |
| `:disable-slash-commands` | Boolean | True disables native skills |
| `:exclude-dynamic-system-prompt-sections` | Boolean | True moves native machine-dependent sections into the first user message |

`:hermetic true` means `"full"`. Full selects no setting sources; project selects
only `"user"`. Both force strict MCP config and exclusion of dynamic prompt
sections. Explicit settings that contradict these expansions are rejected, so a
preset cannot silently override a caller option. False adds no preset behavior.
This is an explicit option bundle, not proof of a hermetic process, and it does
not add bare mode or change credentials.

Excluding dynamic system-prompt sections conflicts with a custom replacement
system prompt, inline or file, because native Claude would ignore the exclusion.
This also applies when the exclusion comes from a hermetic preset.

Bare mode is not a neutral auth-preserving isolation option: current native help
restricts first-party authentication to API key or an explicit settings helper,
skipping OAuth/keychain reads. Safe mode retains normal auth/model/permission
behavior while disabling broad customizations; managed settings still apply.
Clajent leaves these decisions to the explicit caller.

### Recipe turns without user settings

cj recipe turns are hermetic by default and pass a `:context` instead of these
options (see [CONTEXT-HERMETICITY.md](CONTEXT-HERMETICITY.md)). This section
describes ambient turns (`--ambient`).

cj recipes that run an ambient Claude turn (`work-issue`, `review-pr`) pass
`:setting-sources ["project" "local"]`, leaving out the `user` source.
`--user-settings`, or `:recipes NAME {:user-settings true}` in the user's own
`cj.edn` (not a project's), passes
`["user" "project" "local"]` instead. The result reports `:user-settings` and
`:settings-sources`. `disableAllHooks` is not used because it also turns off the
hooks a recipe passes through `--settings`; `--bare` is not used because it
changes authentication.

A recipe run with a spend cap (`--budget-usd N`, or `:budget-usd` under
`:recipes NAME` or on a tier in the user's own `cj.edn`) passes
`:max-budget-usd` with what is left of the cap when each turn starts; turns a
recipe runs together each get a share of what is left instead (see
`--budget-usd` in [cj/README.md](../cj/README.md)). A turn that reaches it fails with error kind
`:max-budget`; a recipe that would start another turn after the cap is spent
stops with error kind `:budget` instead.

Observed with Claude Code on 2026-10-28, from the `init` event of a print-mode
turn run with `--setting-sources project,local` against one with all three
sources:

- Not loaded without `user`: `~/.claude/settings.json` hooks (no `SessionStart`
  hook ran), the plugins it enables and their skills and hooks, user skills
  under `~/.claude/skills`, and MCP servers from user configuration and
  claude.ai connectors (the `mcp_servers` list was empty).
- Still loaded: Claude Code's built-in skills and plugins bundled with the
  installation (they appeared in both runs), the repository's project and local
  settings, its `CLAUDE.md`, and settings passed through `--settings`. A
  `deny-writes` turn hook passed through `--settings` still fired.
- `~/.claude/CLAUDE.md` still loads without `user`: asked to quote it, a turn
  run with `--setting-sources project,local` quoted one of its lines verbatim.
  Its `@` imports do not load. An earlier run in which the turn reported no
  user memory was wrong.
- A repository's `AGENTS.md` does not load. Claude Code reads `CLAUDE.md`, not
  `AGENTS.md`; asked to quote a line of this repository's `AGENTS.md`, the turn
  reported it as not visible. Codex reads a project's `AGENTS.md` itself.

For a repository's instructions to reach recipe turns, keep them in
`CLAUDE.md`, or keep them in `AGENTS.md` and add a `CLAUDE.md` that imports it:

```markdown
@AGENTS.md
```

When a repository has an `AGENTS.md` that its `CLAUDE.md` does not import (or
has no `CLAUDE.md`), the recipes pass it to the Claude turn with
`:append-system-prompt-file`, and the result reports `:instructions [PATH]`.
`:instructions` is `[]` otherwise, and always for Codex.

Rules that must hold, such as commit message format, are better checked than
left to what a turn happens to load. This repository's `cj run check` checks
em dashes in tracked text and commit messages on the branch.

Codex turns started by recipes get the equivalent through `:ignore-user-config`;
see [CODEX-OPTIONS.md](CODEX-OPTIONS.md#recipe-turns-without-user-config).

## Sessions and output controls

| Provider option | Type | Native mapping / behavior |
| --- | --- | --- |
| `:continue-session` | Boolean | True → `--continue`, explicitly selects latest conversation in cwd |
| `:session-id` | UUID string | `--session-id UUID`; caller-selected session identity |
| `:fork-session` | Boolean | True → `--fork-session`, creates a new native conversation from a selected one |
| `:no-session-persistence` | Boolean | True → `--no-session-persistence` |
| `:name` | String | `--name NAME`, native session display name |
| `:worktree` | Boolean or name string | True → bare `--worktree`; name → `--worktree NAME`; false omitted |
| `:brief` | Boolean | True enables native SendUserMessage tool; it is not an answer-length limit |
| `:include-partial-messages` | Boolean | True emits native partial-message events |
| `:include-hook-events` | Boolean | True emits native hook lifecycle events |
| `:forward-subagent-text` | Boolean | True forwards native subagent text/thinking with parent references |
| `:prompt-suggestions` | Boolean | Emits explicit `--prompt-suggestions true/false` |
| `:debug` | Boolean | True emits bare `--debug`, unless a filter supplies its value |
| `:debug-filter` | String | `--debug FILTER` |
| `:debug-file` | Path string | `--debug-file PATH`, implicitly enables native debug |

Exact resume and explicit continue are mutually exclusive.
Forking requires a selector. A session ID combined with a selector requires
forking; a fresh caller-selected UUID needs no fork. These checks apply equally
to native `:resume` and common `:session`. Clajent never silently continues the
latest session; callers must request `:continue-session true` deliberately.

An observed session ID with no-session-persistence is still evidence of the
current native conversation, not a guarantee that a later invocation can resume
it. Worktree mode can make the agent work in a different directory from the
process's launch cwd. Return values preserve the native session actually observed.

Debug false conflicts with a debug filter or file. Debug true plus a filter emits
the valued debug option once. Other boolean flags generally emit only for true,
so false usually means “do not add this flag,” not “override every native setting.”
Chrome and prompt-suggestions have the explicit false forms described above.

## Transport assertions and unsupported capabilities

These optional values can assert the runner's existing transport, but cannot
change it:

| Option | Accepted value |
| --- | --- |
| `:output-format` | `"stream-json"` |
| `:input-format` | `"text"` |
| `:verbose` | `true` |
| `:prompt-via-stdin` | `true` |
| `:replay-user-messages` | `false` only, omitted from argv |
| `:tmux` | `false` only, omitted from argv |
| `:ide` | `false` only, omitted from argv |

`:from-pr` is recognized but rejected: although both wrappers expose this flag,
Claude 2.1.296 performs PR-linked lookup only in its interactive startup path.
Passing it to print mode can start a fresh conversation. Resolve a session ID
first and use `:resume` or common `:session` instead. Similarly, `:ide true` is
rejected because the native print path does not wire up IDE auto-connect.
Explicit Chrome integration is supported by the native print startup path;
its runtime behavior remains untested here.

Different values fail before launch. Input stream-json, live duplex/control
responses, stdio permission handlers, terminal sessions, background/cloud/
desktop/Remote Control/teleport modes, interactive pickers, service commands,
arbitrary argv, environment management, and host retry policies are outside this
runner. Hidden thinking-mode/display, task-budget, and plan-workflow options are
not exposed. Unknown keys fail rather than being forwarded or
silently ignored.

Forwarded child events retain their parent tool reference in common event data
(`:parent-tool-use-id`) and their complete native payload. They cannot replace
the root session, progress buffer, or terminal result. Root partial-message text
resets at each native message boundary; thinking and tool-input deltas remain
native evidence rather than answer text.

Host callbacks use a separate bounded observer with a 64-event queue. Overflow
and closure discards are reported under observer facts; callbacks do not block
protocol parsing. Quick callbacks get a bounded delivery grace, while admitted
callbacks may outlive completion. This is observation, not a guaranteed lossless
recording interface. See README.md for closure and counter semantics.

No other parser or lifecycle guarantees are widened by passing native settings. Keep
callbacks quick, use snapshots for compact progress, and keep execution status,
local contract reports, and evidence of assignment correctness separate.
