# Context hermeticity

A turn that runs without supervision should see the context it is given and
nothing it picks up from the machine. The `:context` request option says which
of the two a turn gets. It is accepted by `clajent.core` requests (and so by
`clajent.task/agent!` and durable steps, which pass requests through) and by
`clajent.session` opening requests.

```clojure
{:mode :hermetic                          ; or :ambient
 :house-rules ["/abs/house-rules.md"]     ; put back: the operator's standing rules
 :instructions ["/abs/repo/AGENTS.md"]    ; put back: the project's instructions
 :keep #{:cwd :git-status :user-settings} ; optional
 :env-passthrough ["HTTPS_PROXY"]}        ; optional
```

Without `:context`, or with `{:mode :ambient}`, the CLI runs as it would
without clajent. `:ambient` takes no other keys. Paths must be absolute.
`plan` reads the house rules and instruction files and fails with
`:invalid-input` and the file's path when one is missing; validation alone reads
nothing. The files together may hold at most 100,000 bytes.

## What a hermetic turn gets

**Claude**

| Ambient source | How it is sealed |
|---|---|
| user, project and local settings, with their hooks, plugins and MCP servers | `--setting-sources ""` and `--strict-mcp-config` |
| `CLAUDE.md`, `CLAUDE.local.md`, `.claude/CLAUDE.md`, rules files | `claudeMdExcludes` in `--settings`: globs for each name, and absolute paths in the user's config directory and in the cwd and every directory above it (lexical and canonical) |
| auto-memory | `autoMemoryEnabled false` in `--settings` |
| per-machine prompt sections (cwd, environment, memory paths, git status) | `--exclude-dynamic-system-prompt-sections`, unless `:keep` has `:cwd` or `:git-status`, or the request sets its own system prompt |
| environment | the allowlist below |

The CLI describes `--exclude-dynamic-system-prompt-sections` as moving those
sections from the system prompt into the first user message, not removing them.
Settings passed through `--settings` still apply, so turn hooks keep working;
the request's `:settings` must be a map for that reason. House rules and then
instructions are appended to the system prompt (`--append-system-prompt`), each
headed `Contents of PATH (house rules):` or `(instructions):`, after any
`:append-system-prompt` text the request has.

`:setting-sources`, `:hermetic`, `:strict-mcp-config false`, settings as a file
path or JSON text, and `:append-system-prompt-file` together with house rules or
instructions are refused with `:unsupported-configuration`, rather than
overridden.

**Codex**

| Ambient source | How it is sealed |
|---|---|
| `config.toml`, `hooks.json`, `AGENTS.md`, skills, rules, plugins in the user's `CODEX_HOME` | a generated `CODEX_HOME` per turn or session; `codex exec` also gets `--ignore-user-config` and `--ignore-rules` |
| the project's `AGENTS.md` | `-c project_doc_max_bytes=0` |
| environment | the allowlist below |

The generated home is a temporary directory holding links to the user's
`auth.json` and `sessions/` (created when missing, so transcripts land where
`clajent.recall` reads them) and an `AGENTS.md` with the house rules and then
the instructions. It is deleted, without following links, when the turn ends
or the session closes. Codex writes its other state (logs, caches) inside it,
and that is deleted too. `:profile` is refused. Codex still names the cwd and
time zone in its prompt; `:keep` does not change Codex.

**Environment.** The child starts from an empty environment with these
variables copied from the parent when set: `PATH`, `HOME`, `USER`, `SHELL`,
`LANG`, every `LC_*`, `TERM`, `TMPDIR`, the provider's credential variables
(Claude: `ANTHROPIC_API_KEY`, `ANTHROPIC_AUTH_TOKEN`, `ANTHROPIC_BASE_URL`,
`CLAUDE_CODE_OAUTH_TOKEN`, `CLAUDE_CONFIG_DIR`; Codex: `OPENAI_API_KEY`,
`OPENAI_BASE_URL`, `CODEX_API_KEY`), and the names in `:env-passthrough`. Codex
also gets `CODEX_HOME`. Proxies, cloud provider settings (Bedrock, Vertex) and
anything else a turn needs go in `:env-passthrough`.

**`:keep :user-settings`** loads the user's own provider settings within a
hermetic turn: Claude gets `--setting-sources user` without
`--strict-mcp-config`, and Codex gets a link to `config.toml` without
`--ignore-user-config`. `CLAUDE.md` files, auto-memory, Codex's home `AGENTS.md`
and skills, and the environment stay sealed.

## Results

A request with `:context` reports what the turn was given under `:context` in
its result (for sessions, in the opening facts):

```clojure
{:mode :hermetic
 :house-rules [{:path "/abs/house-rules.md" :bytes 812}]
 :instructions [{:path "/abs/repo/AGENTS.md" :bytes 2040}]
 :keep #{}
 :env ["HOME" "LANG" "PATH" "SHELL" "TERM" "TMPDIR" "USER"]}  ; names, never values
```

`plan` returns the same map under `:context`, the kept variable names under
`:env`, and for Codex the home to generate under `:codex-home`.

## Limits

- Sealing governs what the CLI loads, not the filesystem. A turn with read
  tools can still open `~/.claude/CLAUDE.md` or any other file it can reach.
- `claudeMdExcludes` does not apply to managed policy `CLAUDE.md` files, and
  managed settings still apply to Claude.
- `--bare` is not used: it authenticates only with an API key or an
  `apiKeyHelper` and never reads OAuth or the keychain. `--safe-mode` is not
  used either: it also turns off the hooks passed through `--settings`.
- Codex authentication comes through the linked `auth.json`; a token Codex
  refreshes is written through the link to the user's file. Credentials kept
  in a keyring by `config.toml` are not reachable from the generated home.
- Resuming a Codex session in a hermetic turn finds its transcript through the
  linked `sessions/`; the thread index Codex keeps in its home is not linked.

The opt-in `test:live:context` group (see [LIVE-TESTS.md](LIVE-TESTS.md))
places a marker in each ambient source and checks that only the house rules
marker reaches a real turn.

## cj

cj's recipe turns are hermetic by default. The user's own
`~/.config/cj/cj.edn` sets the context; a project's `.cj/cj.edn` cannot, since
it can come from a checked-out branch:

```clojure
{:context {:mode :hermetic                       ; or :ambient
           :house-rules ["~/.config/cj/house-rules.md"]
           :project-instructions true            ; the default
           :env-passthrough ["HTTPS_PROXY"]
           :keep #{:cwd}}}
```

House rules paths may start with `~/`; relative ones are under the user config
directory (`~/.config/cj`, or `$XDG_CONFIG_HOME/cj`). With `:project-instructions true` a turn is given the
repository's `AGENTS.md`, `CLAUDE.md` and `.claude/CLAUDE.md` (at the
repository root, then in the turn's directory, each file once) as
`:instructions`, for either provider. `--ambient` on a recipe run, or `:mode
:ambient`, runs the turn as recipe turns ran before `:context`: Claude with
`--setting-sources project,local` and the checkout's `AGENTS.md` appended,
Codex with `--ignore-user-config`. `--user-settings` adds `:keep
:user-settings` to a hermetic turn. `cj config init` copies `~/.claude/CLAUDE.md`
to `house-rules.md` beside the config it writes when that file does not exist,
and names it under `:context` (`--no-house-rules` skips this). `cj doctor`
lists a `:context` it cannot use, such as a house rules file that does not
exist, under `:config :problems`.
