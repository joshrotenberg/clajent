# Gemini one-turn options

`:provider :gemini` runs one headless turn of the Gemini CLI through
`clajent.core` (`plan`, `start!`, `run!`, `events`, `conversation`). Owned
sessions (`clajent.session`) do not take it; the CLI's `--acp` mode is the
route for that, and is not wrapped yet.

```clojure
(require '[clajent.core :as agent])

(agent/run! {:provider :gemini
             :cwd "/absolute/existing/directory"
             :prompt "Answer in one sentence. What is 2 + 2? Do not use tools."
             :timeout-ms 120000
             :provider-options {:approval-mode "plan" :skip-trust true}})
```

## Evidence and limits

Everything here was checked against installed **Gemini CLI 0.74.1** on Linux:
its `--help`, and real headless runs for a fresh turn, a resumed turn, an
unknown model, an untrusted directory and a home with no sign-in. A run with a
tool call showed its `tool_use` and `tool_result` events; it was stopped before
its result while the API was answering 503.
The default tests use a Python double (`test/fixtures/gemini.py`) that prints
the same event shapes; they never start the CLI.

clajent starts `gemini --output-format stream-json`, writes the prompt to stdin
and closes it. With stdin not a terminal the CLI runs headless without
`--prompt`, so the prompt is never an argument.

## Common request fields

| Field | Gemini |
|---|---|
| `:model` | `--model MODEL`. Without it the CLI picks (`auto`). |
| `:session` | `--resume ID`. The id must be a hyphenated UUID: `--resume` also takes `latest` and an index, which do not name one session, so they are refused. A resumed turn that reports another session id fails with `:kind :protocol`, `:reason :session-mismatch`. |
| `:output-schema` | Refused at `plan` with `:kind :unsupported-configuration`, `:reason :no-structured-output`. The CLI has no JSON Schema flag. Ask for the shape in the prompt and check the answer yourself. |
| `:context` | `{:mode :ambient}` only. A hermetic context is refused at `plan`: clajent has no rules yet for sealing the CLI's settings, `GEMINI.md` files, extensions, hooks and MCP servers. |
| `:timeout-ms`, `:idle-timeout-ms`, `:metadata` | As for the other providers. |

## Provider options

Nine options. A boolean emits its flag when `true` and nothing when `false`. A
vector option is given once per value as `--flag=VALUE`, so a value cannot be
read as another option; an empty vector emits nothing. Values are nonblank
strings without NUL or a comma, because the CLI splits list values on commas.

| Option | Value | Flag |
|---|---|---|
| `:approval-mode` | `"default"`, `"auto_edit"`, `"yolo"` or `"plan"` | `--approval-mode MODE`. `plan` is read-only; `yolo` approves every tool call. |
| `:sandbox` | Boolean | `--sandbox` |
| `:skip-trust` | Boolean | `--skip-trust`: trust the working directory for this turn. See [Trust](#trust). |
| `:session-id` | Hyphenated UUID string | `--session-id UUID`: the id of a new session. Refused together with `:session`. |
| `:policy` | Vector of strings | `--policy=PATH` each |
| `:admin-policy` | Vector of strings | `--admin-policy=PATH` each |
| `:include-directories` | Vector of strings | `--include-directories=DIR` each |
| `:extensions` | Vector of strings | `--extensions=NAME` each. Without it the CLI uses every extension. |
| `:allowed-mcp-server-names` | Vector of strings | `--allowed-mcp-server-names=NAME` each |

Not supported: `--yolo` (use `:approval-mode "yolo"`), the deprecated
`--allowed-tools`, `--worktree`, `--session-file`, `--raw-output`, `--debug`
and the listing and deleting flags. An option that is not in the table is
refused with `:kind :unsupported-configuration`.

## Events

| Native event | Common event |
|---|---|
| `init` (`session_id`, `model`) | `:run-state`, `{:state :running :session-id ...}` |
| `message` with `role` `assistant` | `:message`, `{:text content}`; the CLI sends text in pieces (`delta` true) |
| `message` with `role` `user` (the prompt, echoed) | `:unknown` |
| `tool_use` (`tool_name`, `tool_id`, `parameters`) | `:tool`, `{:name :id :native-type "tool_use"}` |
| `tool_result` (`tool_id`, `status`, `output`) | `:tool`, `{:id :native-type "tool_result" :status}` |
| `result` (`status`, `stats`, `error`) | `:run-state`, `{:state :completed}` or `{:state :failed}` |

Every event keeps the original in `:native`. `:retain-events` keeps `message`,
`tool_use` and `tool_result` events.

## Results

- `:text` is the assistant text after the last tool call, put together from
  the delta messages. The `result` event carries no text. A turn that ends on
  a tool call keeps the text before it.
- `:session` is the `session_id` of `init`. `conversation` resumes it.
- `:usage` comes from the result's `stats`: `:input-tokens`, `:output-tokens`,
  `:cached-input-tokens` (`cached`) and `:total-tokens`. The whole `stats`
  object, with its per-model counts, is in `:native :usage`.
- `:cost-usd` and `:context-size` are `nil`: the CLI reports neither.
- `:native :model` is the model `init` named.

## Failures

| What happened | Result |
|---|---|
| The CLI printed a `result` with `status` `error` (an unknown model, an API error) | `:failed`, `:error {:kind :provider :message <the CLI's message> :provider-exit-code 1}` |
| No sign-in and no API key: exit 41, a message on stderr, no events | `:failed`, `:error {:kind :provider :reason :not-signed-in :provider-exit-code 41}` |
| The working directory is not trusted: exit 55, a message on stderr, no events | `:failed`, `:error {:kind :provider :reason :untrusted-directory :provider-exit-code 55}` |
| The stream ended without a `result`, or with no assistant text | `:failed`, `:error {:kind :protocol}` |

What the CLI wrote on stderr is in `:native :stderr`. An error result's only
detail is message text, which clajent does not classify, so a rate limit or an
overloaded model stays `:kind :provider`, not `:capacity` or `:usage-limit`.

The CLI retries a failed API call by itself and reports each attempt on stderr
only. A turn can be silent on stdout for minutes while it does: in one checked
run the first event after the prompt came 145 seconds later, after two 503
answers and a failed request. Stderr does not reset the idle clock, so set `:idle-timeout-ms` with
that in mind, or use `:timeout-ms`.

## Trust

In a directory the CLI has not been told to trust, a headless run stops at once
with exit 55. `:skip-trust true` trusts the turn's `:cwd` for that turn. clajent
does not add it by itself: trust decides whether the CLI uses what the
directory itself configures, so it stays the caller's choice. The environment
variable `GEMINI_CLI_TRUST_WORKSPACE=true` does the same for a whole process.
