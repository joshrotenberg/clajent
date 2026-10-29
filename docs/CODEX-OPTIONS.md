# Codex exec-runner options

This reference covers **31 provider options** for fresh `codex exec`,
UUID-targeted `codex exec resume` and explicit `codex exec fork`, with restrictions for settings that
only apply to a new thread, plus the existing common request fields and
continuation identity checks. It is a bounded expansion, not the full Codex
CLI or wrapper surface. Remaining options are listed under "Not yet supported" below.

Clajent keeps one process per turn, a text prompt on stdin, JSONL events on stdout,
and a library-owned final-message file. Both stdout frames and final-message
files have fixed 1 MiB raw-byte limits; oversized answers fail before decoding.
Only regular non-symlink answer files are read. These are host policies, not
native provider options. Blocking native calls, common `run!`, and
common `start!` use the same planning and execution path. Explicit options are
preserved on continuation; they are not silently dropped because a native
subcommand lacks a similarly named flag.

## Evidence and limits

The option mappings were checked against installed **Codex CLI 0.162.0** help,
the corresponding upstream `rust-v0.162.0` exec argument declarations, and these
read-only wrapper references:

- Rust `codex-wrapper`: `8af7cfbd54d87a5812f33196ece369160caee9d2`.
- Elixir `codex_wrapper_ex`: `5a886b560cc0509294d179562ec31b5516ca2e7d`.

In particular, upstream `codex-rs/exec/src/cli.rs` declares comma-delimited image
values for exec, resume, and fork. Clajent rejects commas in image paths so one
requested image cannot become several native arguments.

The same version's `codex-rs/exec/src/lib.rs` also establishes that worktree
creation is incompatible with resume, ephemeral mode, and ignoring user config,
and that resuming preserves the existing thread source. Clajent rejects those
requests rather than relying on an ignored flag or a later native failure.

Reasoning/search configuration fields and explicit continuation overrides were
also checked against the matching native
[configuration declarations](https://raw.githubusercontent.com/openai/codex/rust-v0.162.0/codex-rs/config/src/config_toml.rs)
and [session initialization](https://raw.githubusercontent.com/openai/codex/rust-v0.162.0/codex-rs/core/src/session/mod.rs).

Profiles, OSS/local-provider selection, added directories, and color use the
parent exec arguments, before `resume` when continuing. Their native route was
checked through the version-matched source and offline help; the reference
wrappers' smaller resume builders do not expose that route. Profile names follow
the native grammar in
[configuration types](https://raw.githubusercontent.com/openai/codex/rust-v0.162.0/codex-rs/protocol/src/config_types.rs),
and color is handled by the
[exec implementation](https://raw.githubusercontent.com/openai/codex/rust-v0.162.0/codex-rs/exec/src/lib.rs).

Request/planning tests and synthetic CLI fixtures verify validation, argv/stdin,
and fresh/resume transport parity. These options have
not been exercised with live provider calls. Native help/source establishes available syntax; fixture success
does not establish feature behavior, account access, local file availability,
model support, worktree creation, or successful continuation. Opt-in live checks
are described in [LIVE-TESTS.md](LIVE-TESTS.md).

## No continuation after the turn

`codex exec` runs one turn and exits after `turn.completed`. It has no
equivalent of Claude print mode's background-task continuation, which emits a
second terminal event in the same invocation (see
[CLAUDE-OPTIONS.md](CLAUDE-OPTIONS.md#continuation-after-background-tasks)).
This was checked live with Codex CLI 0.163.0. The turn started a detached shell
command and ended without waiting. The JSONL had one `turn.completed`, the
process exited 0, and no later events arrived. The command's output file was
never written. Clajent still treats a second `turn.completed` or `turn.failed`
as a `:protocol` error.

## Error events before a completed turn

Codex reports stream retries as top-level `error` events. This was checked live
with Codex CLI 0.165.0 by routing a run through a local proxy that dropped the
first response stream. The JSONL had
`{"type":"error","message":"Reconnecting... 1/5 (stream disconnected before completion: ...)"}`
followed by the agent message and `turn.completed`, and the process exited 0.
When retries run out, Codex emits a final `error` and then `turn.failed`.

A turn that ends in `turn.completed` with a nonblank last message is therefore
`:completed` even if `error` events came before it. Those events stay in
`:native :error-events` in order (the last 16, with long strings cut as in
retained events), and the last one in `:native :error-event`. An `error` event
that arrives after `turn.completed` still fails the turn.
An `error` event still fails the turn when there is no completed turn or the
last-message file is missing or empty.

## Inspecting a request

This example only inspects a plan. It launches no provider and creates no
temporary artifacts. The cwd must already exist; image paths are passed through
without checking that their files exist.

```clojure
(require '[clajent.core :as agent])

(def request
  {:provider :codex
   :prompt "Describe the supplied diagram. Do not modify any files."
   :cwd (System/getProperty "user.dir")
   :timeout-ms 120000
   :provider-options
   {:sandbox "read-only"
    :approval-policy "never"
    :reasoning-effort "medium"
    :reasoning-summary "concise"
    :verbosity "low"
    :web-search "disabled"
    :images ["diagrams/architecture.png"]
    :strict-config true
    :json true
    :prompt-via-stdin true}})

(agent/plan request)

;; Illustrative UUID only; execution needs an observed, recorded thread UUID.
;; Inspect continuation with that explicit UUID and the same provider options.
(agent/plan
 (assoc request
        :prompt "Summarize the main boundary in one sentence."
        :session {:provider :codex
                  :id "019b1e96-6935-7a02-a61e-325504b0b832"}))
```

Native `clajent.codex/exec!` accepts a flat map: put `:sandbox`, `:images`, and
the other provider options beside `:prompt` and `:cwd`, and use `:resume` for the
session ID. For example, this value describes the same initial request without
launching it:

```clojure
(def native-options
  {:prompt "Describe the supplied diagram. Do not modify any files."
   :cwd (System/getProperty "user.dir")
   :timeout-ms 120000
   :sandbox "read-only"
   :approval-policy "never"
   :reasoning-effort "medium"
   :reasoning-summary "concise"
   :verbosity "low"
   :web-search "disabled"
   :images ["diagrams/architecture.png"]
   :strict-config true
   :json true
   :prompt-via-stdin true})
```

The five parent exec controls also survive explicit continuation. This only
inspects their placement; it does not read the profile, contact a local model
service, or launch a provider:

```clojure
(def configured-request
  (update request :provider-options merge
          {:profile "review"
           :oss true
           :local-provider "ollama"
           :add-dirs ["../shared,notes"]
           :color "never"}))

(:argv
 (agent/plan
  (assoc configured-request
         :session {:provider :codex
                   :id "019b1e96-6935-7a02-a61e-325504b0b832"})))
;; Begins ["exec" "--profile" "review" "--oss"
;;         "--local-provider" "ollama" "--add-dir" "../shared,notes"
;;         "--color" "never" "resume" ...]
```

Native `exec!` and common execution functions accept a separate host-options map
with `:binary` and `:on-event`. `plan` also accepts that map for inspection.
`:binary` selects the executable; native callbacks receive the original
string-keyed JSON event map, while common callbacks receive an envelope with that
map under `:native`. There is no host `:env`, `:inherit-env`, or raw argv option.
The child process inherits the host environment normally.

Host callbacks use a separate bounded observer with a 64-event queue. Overflow
and closure discards are reported under observer facts; callbacks do not block
protocol parsing. Quick callbacks get a bounded delivery grace, while admitted
callbacks may outlive completion. This is observation, not a guaranteed lossless
recording interface. See README.md for closure and counter semantics.

## Common request fields

| Field | Type and placement | Meaning |
| --- | --- | --- |
| `:provider` | Common map only; `:codex` | Select the Codex runner |
| `:prompt` | Required nonblank string without NUL | Text stdin; multiline, Unicode, and leading-hyphen text remain data |
| `:cwd` | Required absolute existing directory | OS process working directory |
| `:model` | Optional nonblank native model string, no leading `-` | `--model VALUE`; omitted means native default |
| `:timeout-ms` | Optional positive signed-64-bit integer | Invocation deadline, not model token/turn budget |
| `:metadata` | Optional ordinary EDN map | Caller data; not sent to the provider |
| `:resume` | Native flat map only; canonical hyphenated UUID string | Pass the recorded thread UUID; no name or latest-session lookup |
| `:session` | Common map only | `{:provider :codex :id "019b1e96-6935-7a02-a61e-325504b0b832"}`; provider must match and ID must be a canonical hyphenated UUID string |
| `:output-schema` | Native or common map | JSON-compatible schema object or boolean, serialized to a library-owned file |

Optional keys must be omitted rather than set to nil. JSON schema object keys
must be strings, JSON arrays vectors, and scalar values JSON-compatible.
Clajent validates the data shape, not the complete JSON Schema specification.
The same schema-file transport is available on fresh and resumed turns. A
decoded JSON null remains a present nil value; it is distinct from missing
structured output.

Codex continuation requires a 36-character UUID string: hexadecimal groups of
8-4-4-4-12 digits separated by hyphens. Uppercase and lowercase hex are accepted;
Clajent does not trim or coerce the supplied value. Names, compact UUIDs, UUID
objects, URNs, braces, and surrounding whitespace are rejected before launch
with `:invalid-input`. Claude's continuation validation is unchanged.

This boundary follows the version-matched native implementation: Codex 0.162.0
can start a fresh thread when a supplied name has no match, while its UUID path
requests an explicit resume and errors if it cannot resume that thread.
[Native execution implementation](https://raw.githubusercontent.com/openai/codex/rust-v0.162.0/codex-rs/exec/src/lib.rs).

A Codex continuation can complete successfully only when the `thread.started`
event reports the requested UUID, compared case-insensitively, in addition to
the normal terminal and final-message checks. An otherwise successful turn with
missing or mismatched identity becomes a `:protocol` failure, with observed raw
evidence retained. The result preserves the observed UUID's spelling; it never
substitutes the requested UUID when observation is absent or different.

This verifies identity at completion. It is not a live policy guarantee or a
promise to cancel before the native process can have effects. No live call was
added for these continuation checks.

Do not duplicate common fields inside `:provider-options`. There is no shared
top-level effort, system-prompt, or config-overrides field.

## Supported provider options

All 31 entries below work in the native flat map and common `:provider-options`.
Worktree creation and thread-source selection apply to new threads (fresh/fork),
and are rejected on resume. Fork-from selects fork and conflicts with resume;
the other settings support fresh, resumed and forked turns. Native enums are strings. Omitted options do
not add their native flags or settings; this preserves the native CLI's loaded
defaults. Boolean `false` omits a switch and does not actively undo a setting
loaded elsewhere. Empty vectors emit no flags.

| Key | Accepted value | Native mapping and meaning |
| --- | --- | --- |
| `:sandbox` | `"read-only"`, `"workspace-write"`, `"danger-full-access"` | `-c sandbox_mode="VALUE"` on both transports; exec resume lacks a `--sandbox` flag |
| `:approval-policy` | `"on-request"`, `"never"` | `-c approval_policy="VALUE"` on both transports |
| `:reasoning-effort` | Nonblank string without NUL or unpaired UTF-16 surrogates | `-c model_reasoning_effort="VALUE"`; accepts native custom effort strings; model support is provider-owned |
| `:reasoning-summary` | `"auto"`, `"concise"`, `"detailed"`, `"none"` | `-c model_reasoning_summary="VALUE"` |
| `:verbosity` | `"low"`, `"medium"`, `"high"` | `-c model_verbosity="VALUE"` |
| `:web-search` | `"disabled"`, `"cached"`, `"indexed"`, `"live"` | `-c web_search="VALUE"`; requested search mode, subject to native resolution; cached can become live under full access |
| `:rollout-budget` | Ordinary map with required `:limit-tokens` and optional reminders/weights | One `-c features.rollout_budget={...}` value, including `enabled=true`; both fresh/resume |
| `:config-overrides` | Ordered vector of `key=value` strings using bare dotted keys | Repeated `-c ENTRY`, preserving strings/order; explicit ownership and overlap checks |
| `:fork-from` | Exact hyphenated UUID string | Selects `exec fork SOURCE_UUID -`; mutually exclusive with native resume/common session |
| `:profile` | Nonempty ASCII name matching `[A-Za-z0-9_-]+` | Parent `--profile NAME`; layers `$CODEX_HOME/NAME.config.toml` |
| `:oss` | Boolean | True emits parent `--oss`; requests native local OSS provider mode |
| `:local-provider` | Nonblank string without NUL | Parent `--local-provider VALUE`; built-ins include `"lmstudio"` and `"ollama"`, and native configured provider IDs are allowed; requires explicit `:oss true` |
| `:add-dirs` | Vector of nonblank strings without NUL; commas allowed | Repeated parent `--add-dir PATH`; additional requested workspace roots |
| `:color` | `"always"`, `"never"`, `"auto"` | Parent `--color VALUE`; controls native stderr ANSI color, not JSON stdout |
| `:approve-for-me` | Boolean | True emits parent `--approve-for-me`; native selects automatic review, on-request approvals and workspace-write sandboxing |
| `:full-auto` | Boolean | True selects `-c sandbox_mode="workspace-write"`; compatibility setting with no approval-policy change or deprecated flag |
| `:images` | Vector of nonblank strings without NUL or commas | Repeated `--image PATH`; native image attachments |
| `:enabled-features` | Vector of bare feature names | Repeated `--enable NAME`; names are not checked against the installed feature registry |
| `:disabled-features` | Vector of bare feature names | Repeated `--disable NAME` |
| `:strict-config` | Boolean | True emits `--strict-config`; native rejects unknown config.toml fields |
| `:skip-git-repo-check` | Boolean | True emits `--skip-git-repo-check`; permits execution outside a Git repository |
| `:ephemeral` | Boolean | True emits `--ephemeral`; requests no persisted session files |
| `:ignore-user-config` | Boolean | True emits `--ignore-user-config`; skips `$CODEX_HOME/config.toml`, while auth still uses `CODEX_HOME` |
| `:ignore-rules` | Boolean | True emits `--ignore-rules`; skips user/project execpolicy rules |
| `:worktree` | Boolean | True emits `--worktree`; fresh/fork only, requests a new managed Git worktree; false is accepted on resume and emits no flag |
| `:thread-source` | Nonblank string without NUL | `--thread-source VALUE`; source classification for a new or forked thread; rejected on resume because native preserves the existing source |
| `:cyber-access-program` | `"standard"`, `"daybreak_blue"`, `"daybreak_red"` | `--cyber-access-program VALUE`; experimental and OpenAI-provider-only |
| `:dangerously-bypass-approvals-and-sandbox` | Boolean | True emits the same-named flag; requests execution without sandboxing or confirmation prompts |
| `:dangerously-bypass-hook-trust` | Boolean | True emits the same-named flag; permits enabled hooks without persisted hook trust |
| `:json` | Only `true` | Optional assertion of the fixed JSONL transport; `--json` is always emitted |
| `:prompt-via-stdin` | Only `true` | Optional assertion of the fixed stdin transport; prompt is sent to stdin with final positional `-` |

Parent arguments are emitted in profile, OSS, local-provider, add-dirs, color, approve-for-me
order immediately after `exec`, before the selected `resume` or `fork` subcommand. These
six controls are available on all three paths. False booleans and empty add-dirs emit
nothing. Values beginning with `-` use `--flag=VALUE` so they remain values.

Automatic review works on fresh and resumed turns through parent placement.
Native expands `--approve-for-me` into reviewer `auto_review`, approval policy
`on-request`, and sandbox `workspace-write`; exec resume carries the explicit
reviewer override. Matching explicit settings are accepted; contradictory
settings and bypass mode fail before launch. This requests automatic review
without asserting that every action will be approved.
[Native approval expansion](https://raw.githubusercontent.com/openai/codex/rust-v0.162.0/codex-rs/utils/cli/src/shared_options.rs),
[exec reviewer propagation](https://raw.githubusercontent.com/openai/codex/rust-v0.162.0/codex-rs/exec/src/lib.rs).

Full-auto follows both wrappers' sandbox-only replacement for the deprecated
native flag. It emits workspace-write exactly once on both paths, leaves approval
policy unspecified unless supplied, and can combine with automatic review.
Clajent rejects a contradictory explicit sandbox rather than choosing precedence.
False emits nothing and does not undo loaded configuration.

```clojure
;; Provider options only; these maps launch nothing.
{:approve-for-me true}
{:full-auto true :approval-policy "never"}
{:approve-for-me true :full-auto true :approval-policy "on-request"}
```

Profile names identify native configuration layers; they are not file paths or
legacy `[profiles.NAME]` tables. Clajent does not read, create, or verify those
files during planning. The native loader treats a missing named profile as an
empty layer, so spelling a nonexistent name is not proof that a profile was
loaded. Profile selection conflicts with `:ignore-user-config true`, which would
ignore both the base and named profile layers. A same-name legacy profile table
can produce a native migration error; Clajent does not migrate configuration.
[Native profile loader](https://raw.githubusercontent.com/openai/codex/rust-v0.162.0/codex-rs/config/src/loader/mod.rs).

Local-provider is an open ID string, not a two-value enum. The native CLI handles
readiness/default-model behavior for built-in Ollama and LM Studio providers;
other IDs resolve through native `model_providers` configuration. Clajent neither
starts/configures a model service nor verifies model availability during
planning. Setup and model selection remain native behavior.
With OSS enabled and no explicit local-provider, native exec uses its configured
`oss_provider`; if none is configured, it errors instead of opening a selector.
[Native OSS provider handling](https://raw.githubusercontent.com/openai/codex/rust-v0.162.0/codex-rs/utils/oss/src/lib.rs),
[configured provider resolution](https://raw.githubusercontent.com/openai/codex/rust-v0.162.0/codex-rs/core/src/config/mod.rs),
[exec provider selection](https://raw.githubusercontent.com/openai/codex/rust-v0.162.0/codex-rs/exec/src/lib.rs).

Added directories are native workspace-root requests, not independent write
grants. For example, `:add-dirs` does not make a read-only sandbox writable;
Clajent does not invent a conflict between them. Relative paths are passed
through for native resolution against the effective cwd, and planning does not
check the directories. Native configuration deduplicates roots. Commas are preserved in
these paths; only image paths have the native comma-delimiter restriction.
[Native workspace-root construction](https://raw.githubusercontent.com/openai/codex/rust-v0.162.0/codex-rs/core/src/config/mod.rs),
[permission materialization](https://raw.githubusercontent.com/openai/codex/rust-v0.162.0/codex-rs/protocol/src/permissions.rs).

Reasoning effort is an open string because the native type includes custom
values. Known native levels include `"none"`, `"minimal"`, `"low"`, `"medium"`,
`"high"`, `"xhigh"`, `"max"`, `"ultra"`, and `"persistent"`; this is not a promise
that a selected model supports every level. Clajent does not substitute a level
or validate the model's capability catalog. Native model capabilities can
suppress unsupported summary or verbosity settings and normalize reasoning
effort. These controls request native configuration; they do not promise the
exact values eventually sent to a model.
[Native model types](https://raw.githubusercontent.com/openai/codex/rust-v0.162.0/codex-rs/protocol/src/openai_models.rs),
[native configuration types](https://raw.githubusercontent.com/openai/codex/rust-v0.162.0/codex-rs/protocol/src/config_types.rs),
[effort normalization](https://raw.githubusercontent.com/openai/codex/rust-v0.162.0/codex-rs/protocol/src/openai_models/reasoning_effort.rs),
[model request construction](https://raw.githubusercontent.com/openai/codex/rust-v0.162.0/codex-rs/core/src/client.rs).

The four reasoning/search controls are configuration strings on both fresh and
resumed turns. The planner emits string-valued `-c` arguments in stable order:
sandbox, approval, reasoning effort, reasoning summary, verbosity, web search.
It quotes/escapes values as strings; it does not interpret them as raw TOML or
shell syntax. Raw entries are a separate ordered vector described below; there
is no config map serializer or arbitrary argv escape hatch.

Omitting `:web-search` preserves native configuration; `"disabled"` explicitly
requests disabled search. Booleans are not aliases for either behavior. An
explicit web-search mode takes precedence over legacy search feature flags in
the native configuration resolver, so that combination is allowed without a
local conflict error. Native settings remain subject to provider requirements
and runtime policy. **Cached search is not a Clajent guarantee of cache-only
network behavior:** when the native effective permission profile disables
sandboxing (full access), Codex can promote an explicit `"cached"` setting to
`"live"`, unless provider or managed requirements prevent it. Clajent preserves
this native resolution rather than imposing a separate pairwise conflict rule.
[Native configuration and per-turn search resolution](https://raw.githubusercontent.com/openai/codex/rust-v0.162.0/codex-rs/core/src/config/mod.rs).

Feature names must match `[A-Za-z_][A-Za-z0-9_-]*`. For images and thread-source
values beginning with `-`, the planner emits a single `--flag=VALUE` argument so
the value cannot become a flag. List order is retained. Every command gets
library-owned `--output-last-message`; a requested schema adds library-owned
`--output-schema`. Callers cannot replace those paths or redirect JSONL output.

When images are present, a `--` separator precedes the session/stdin positional
arguments. This prevents the variadic fresh-exec image option from consuming the
`-` stdin marker as another image.

An observed session ID on an ephemeral result does not guarantee it can be
resumed later. Clajent returns observed evidence and does not claim the native
session was durably saved.

Native worktree creation requires the `worktrees` feature to be enabled. It may
come from loaded configuration or `:enabled-features ["worktrees"]`; Clajent does
not require a redundant explicit feature flag or inspect loaded configuration.

## Explicit fork selection

```clojure
;; Illustrative source UUID; this value launches nothing.
{:provider-options
 {:fork-from "019b1e96-6935-7a02-a61e-325504b0b832"
  :sandbox "read-only" :approval-policy "never"}}
```

Native flat maps use the same `:fork-from` string alongside prompt/cwd.
Use an observed recorded source UUID; names, compact/URN/braced UUIDs, objects,
nil and whitespace are rejected without coercion. Fork and native `:resume` or
common `:session` are mutually exclusive. Common session keeps exact continuation
semantics. There is no fork-only lifecycle call: this runner requires a literal
prompt and executes it in the child through stdin.

The planner places parent controls before `fork`, shared settings after it and
the source UUID before the stdin marker. Images keep the end-of-options separator.
Native resolves the source and uses thread/fork; missing sources fail rather
than starting a fresh thread. Elixir provides the dedicated exec-fork builder;
the pinned Rust wrapper only has interactive fork, so its transport is not copied.
[Native fork execution](https://raw.githubusercontent.com/openai/codex/rust-v0.162.0/codex-rs/exec/src/lib.rs).

Successful completion requires an observed valid child UUID different from the
source, compared case-insensitively. Missing/invalid child or source reuse produces
a protocol error with source/observed IDs; original output and existing failures
remain intact. Results always retain the observed child, which can be passed to
exact resume. Source IDs are never substituted into results.

Exec JSONL reports only the child ID, without fork ancestry. These checks do not
prove copied history or lineage and do not cancel before native effects. No live
fork was exercised. Ephemeral child IDs do not establish durable future resume.
[Native JSONL identity envelope](https://raw.githubusercontent.com/openai/codex/rust-v0.162.0/codex-rs/exec/src/exec_events.rs).

## Ordered raw config

```clojure
{:config-overrides
 ["model_context_window=64000"
  "shell_environment_policy.inherit=none"
  "features.future_feature=true"]}
```

The vector is native flat option data or common `:provider-options` data. Empty
vectors emit nothing. Each string must contain a first `=` delimiter and a key
matching `[A-Za-z0-9_-]+(?:\.[A-Za-z0-9_-]+)*` after outer ASCII whitespace is
trimmed for comparison. Quoted keys, empty segments, spaces within keys, NUL and
invalid Unicode are rejected. The original string is forwarded unchanged;
values may contain additional equals signs, whitespace and newlines, or be empty.
Leading-dash entries use `--config=ENTRY` to remain option values.

Native interprets the right side as TOML, with its literal-string fallback when
parsing fails. Clajent does not parse or validate that value, read config files,
or claim a config schema check. Native strict-config and effective policy remain
responsible for native field validity. Bare-key syntax is Clajent's bounded
surface; it does not claim every native key spelling.
[Native config parser](https://raw.githubusercontent.com/openai/codex/rust-v0.162.0/codex-rs/utils/cli/src/config_override.rs).

Entries follow typed config values in caller order on fresh/resume. There is no
last-wins precedence policy: duplicate or parent/child paths are rejected, even
when values match. The native `use_legacy_landlock` alias is canonicalized for
these checks. Independent siblings are allowed.

Model, cwd, prompt, session, JSON transport, schema and final-message controls
remain owned by the common request/library and cannot be set through raw config.
Present typed config settings, active full-auto/review/bypass presets, OSS
selection, hook trust, requested worktree enablement and explicit feature names
reserve their config paths. A typed budget owns its entire feature subtree;
an ancestor `features={...}` override therefore also conflicts. Active permission
settings conservatively reserve the `permissions` subtree. Overlaps fail with
`:conflicting-option`, an entry index, config keys and an owner when applicable.
Unselected typed settings can use raw config. These are lexical ownership checks,
not a complete analysis of interactions between native settings or loaded config.

## Native rollout budget

```clojure
{:rollout-budget
 {:limit-tokens 100000
  :reminder-at-remaining-tokens [50000 10000]
  :sampling-token-weight 1.5
  :prefill-token-weight 0.25}}
```

Put this option in the native flat map or common `:provider-options`.
`:limit-tokens` must be an integer from 1 through signed 64-bit maximum.
Reminders default to `[]`; supplied values must be a vector of positive integers
strictly below the limit. Order and duplicates are preserved. Both weights
default to `1.0`; supplied numeric values must be nonnegative and finite when
converted to native 64-bit floats. Nil optional values, records and unknown map
fields are rejected. Presence requests enablement; omit the option to leave
native configuration untouched. There is no nested enabled/disabled switch.

The planner emits one inline TOML table after typed string config values,
with limit, reminders and both weights explicit. A rollout-budget enable or
disable feature flag conflicts with the typed map because a boolean feature
override can replace the table. Clajent rejects that combination instead of
silently dropping caller flags as the Rust wrapper does. Other feature flags
remain available. Elixir exposes generic config but no typed budget builder.

This is the version-matched native rollout meter, an under-development feature.
Native prefers backend-reported budget units, otherwise using weighted output
and non-cached input tokens. One response can cross the limit before accounting
stops further work. It is not a portable total-token or dollar ceiling; host
timeouts and cancellation remain separate. Fixture validation does not establish
live enforcement or a cumulative budget across separate CLI invocations.
[Native budget config fields](https://raw.githubusercontent.com/openai/codex/rust-v0.162.0/codex-rs/features/src/feature_configs.rs),
[config validation](https://raw.githubusercontent.com/openai/codex/rust-v0.162.0/codex-rs/core/src/config/mod.rs),
[native accounting](https://raw.githubusercontent.com/openai/codex/rust-v0.162.0/codex-rs/core/src/rollout_budget.rs).

## Rejections and conflicts

Malformed types, nil optional values, invalid feature names, and comma-containing
image paths fail validation before launch with `:invalid-input`. Unknown keys,
unsupported enum values, and incompatible transport assertions fail with
`:unsupported-configuration`. Conflicting options also use that kind, with
`:reason :conflicting-option`.

- A feature cannot occur in both `:enabled-features` and `:disabled-features`.
- A present `:rollout-budget` conflicts with `"rollout_budget"` in either
  feature vector, to preserve its typed configuration table.
- True `:full-auto` or `:approve-for-me` conflicts with an explicit sandbox other
  than `"workspace-write"`, and with true approval/sandbox bypass. Matching
  workspace-write is accepted; full-auto emits it once.
- True `:approve-for-me` conflicts with an explicit approval policy other than
  `"on-request"`. Full-auto alone leaves approval policy unchanged.
- `:local-provider` requires explicit `:oss true`; native would otherwise ignore
  the selection. Omission of OSS and `:oss false` both fail this combination.
- `:profile` conflicts with `:ignore-user-config true`; native would otherwise
  ignore the selected profile layer.
- `:worktree true` is unsupported on resume. On a fresh or forked turn, it conflicts with
  `:ephemeral true`, `:ignore-user-config true`, or `"worktrees"` in
  `:disabled-features`.
- A present `:thread-source` is unsupported on resume; remove it when continuing
  a request that selected the source of a new thread. These fresh-only capability
  errors include `:capability :fresh-only`.
- A true `:dangerously-bypass-approvals-and-sandbox` conflicts with sandbox
  `"read-only"` or `"workspace-write"`, and with approval `"on-request"`.
  Explicit `"danger-full-access"` and `"never"` are compatible with that flag.
- `:json false` and `:prompt-via-stdin false` are unsupported; neither selects an
  alternate transport.
- Old approval spellings `"untrusted"` and `"on-failure"` are unsupported. Clajent does not translate them to a different approval policy.
- `:effort` and `:search` are unsupported aliases. Use `:reasoning-effort` and
  `:web-search`; put them under `:provider-options` in a common request.

Planning checks cwd existence, but does not read images, create a worktree,
load or validate native configuration files, or discover session state. Native
errors can still occur when an otherwise valid request is executed.

## Recipe turns without user config

cj recipe turns are hermetic by default: a `:context` gives the turn a
generated `CODEX_HOME` with links to the user's `auth.json` and `sessions/`
(see [CONTEXT-HERMETICITY.md](CONTEXT-HERMETICITY.md)). This section describes
ambient turns (`--ambient`).

cj recipes that run an ambient Codex turn (`work-issue`, `review-pr`) pass
`:ignore-user-config true` (`--ignore-user-config`). `--user-settings`, or
`:recipes NAME {:user-settings true}` in the user's own `cj.edn` (not a
project's), leaves it off. The result
reports `:user-settings`.

Observed with Codex 0.163.0 on 2026-10-28, comparing `codex exec` runs with and
without the flag (the turn was asked what it could see):

- Without the flag the turn quoted `~/.codex/AGENTS.md` and context added by a
  `SessionStart` hook from `~/.codex/hooks.json`, and Codex connected to the
  MCP servers from `config.toml`. With the flag it reported neither, and no MCP
  server connection was attempted.
- Authentication still came from `CODEX_HOME`.
- `config.toml` also holds the user's `model`, reasoning effort and project
  trust entries, so a recipe turn without a model from its tier uses Codex's
  default model. Set the model in a cj tier, or opt in to user config.

A hermetic `:context` isolates the turn with a generated `CODEX_HOME` that
links to the user's `auth.json`. `:profile` cannot be combined with
`:ignore-user-config` (see above), and tiers cannot set it.

## Recipe spend budgets

A cj recipe run can carry a spend cap in US dollars: `--budget-usd N`, or
`:budget-usd` under `:recipes NAME` or on a tier in the user's own `cj.edn`
(not a project's). Claude enforces it natively with `--max-budget-usd`. Codex
has no native dollar cap and `codex exec` reports no cost, so the cap does not
limit a Codex turn, and the recipe's result warns when a Codex turn ran under
one. The closest native control is the token-based
[rollout budget](#native-rollout-budget); clajent does not convert dollars to
tokens, because the price per token depends on the model and on how the
backend weighs input, cached and output tokens.

## Per-run hooks

cj recipes attach hooks to the Claude turns they drive (`clajent.cli.hooks`).
Codex turns run without them and their results report `:hooks :unsupported`.
What is known about Codex 0.163.0, from `codex features list`, `codex exec --help`
and strings in the binary, without a live run:

- The `hooks` feature is stable and on by default. Hooks come from
  `.codex/hooks.json` files and from a `[hooks]` table in `config.toml` (user, or
  a trusted project's `.codex/config.toml`), with the same event names as
  Claude (`PreToolUse`, `Stop`, and others) and `matcher`/`hooks` groups.
- `-c` overrides any `config.toml` value by dotted path with a TOML value, so
  `-c 'hooks.Stop=[{hooks=[{type="command",command="cj hook --turn stop-gate"}]}]'`
  is the likely per-run form. It has not been run.
- Hooks need persisted trust: Codex records a `trusted_hash` per hook after
  review in `/hooks`. `:dangerously-bypass-hook-trust` (`--dangerously-bypass-hook-trust`)
  runs enabled hooks without it for one invocation. It is not known whether
  hooks from `-c` are trusted, need the bypass flag, or are ignored.

Supporting Codex needs one live run that sets a hook through `-c` with and
without the bypass flag and checks that it fires. Until then clajent does not
pass the bypass flag on a recipe's behalf.

## Not yet supported

The remaining exec and wrapper surface requires separately verified mappings,
conflict rules, and tests. It is **not currently accepted** merely because a
wrapper or native CLI supports it:

- Additional typed settings, broader config-key syntax, and native
  configuration-file creation or management.
- Latest/all selectors if they fit an explicit noninteractive contract;
  fork-only lifecycle operations and stronger lineage evidence through other transports.
- Review commands and their distinct inputs, output, and lifecycle semantics.
- Any additional host configuration or alternate transports.

The common cwd/model/schema/session fields above already cover their existing
runner responsibilities. Clajent does not add duplicate native controls
for those fields or expose app-server/service commands.
