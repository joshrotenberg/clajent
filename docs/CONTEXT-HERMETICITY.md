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
nothing.

Each file is followed by the files it imports with Claude's `@path` syntax, for
either provider: outside code blocks and inline code, relative to the importing
file, `~/` under the home directory, or absolute, at most five hops deep. An
import that names no file is ignored, and a file already given or imported is
not repeated. Instruction files come from the project, which a checked-out
branch can change, so their imports must be inside the cwd or the directory of
a given instruction file, by real path: an import elsewhere, or a link to a
file elsewhere, is ignored. House rules may import any file. The files and their
imports together may hold at most 1,000,000 bytes; reading stops with
`:invalid-input` once they hold more.

## What a hermetic turn gets

**Claude**

| Ambient source | How it is sealed |
|---|---|
| user, project and local settings, with their hooks, plugins and MCP servers | `--setting-sources ""` and `--strict-mcp-config`; the `permissions.deny` and `permissions.ask` rules of the project's and local settings in the cwd are kept, in `--settings` |
| `CLAUDE.md`, `CLAUDE.local.md`, `.claude/CLAUDE.md`, rules files | `claudeMdExcludes` in `--settings`: globs for each name, and absolute paths in the user's config directory and in the cwd and every directory above it (lexical and canonical) |
| auto-memory | `autoMemoryEnabled false` in `--settings` |
| per-machine prompt sections (cwd, environment, memory paths, git status) | `--exclude-dynamic-system-prompt-sections`, unless `:keep` has `:cwd` or `:git-status`, or the request sets its own system prompt |
| environment | the allowlist below |

The CLI describes `--exclude-dynamic-system-prompt-sections` as moving those
sections from the system prompt into the first user message, not removing them.
Settings passed through `--settings` still apply, so turn hooks keep working;
the request's `:settings` must be a map for that reason. The project's and local
`.claude/settings.json` deny and ask rules are added to its `permissions.deny`
and `permissions.ask`, since they restrict the turn without giving it context
(print mode refuses a call an ask rule matches, and ask rules take precedence
over allow rules); their hooks, allow rules, sandbox and other settings do not
apply (`--ambient` in cj loads them). A settings file that does not parse is
skipped, as Claude skips it.

House rules and then instructions are appended to the system prompt from a
private temporary file (`--append-system-prompt-file`, so they are not in the
process arguments), each headed `Contents of PATH (house rules):` or
`(instructions):`, and `(house rules, imported by PATH):` for an import. A
request's own `:append-system-prompt` text goes first in that file. The file is
deleted when the turn ends or the session closes.

`:setting-sources`, `:hermetic`, `:strict-mcp-config false`,
`:exclude-dynamic-system-prompt-sections false` (use `:keep` instead), settings
as a file path or JSON text, and `:append-system-prompt-file` together with
house rules or instructions are refused with `:unsupported-configuration`,
rather than overridden.

**Codex**

| Ambient source | How it is sealed |
|---|---|
| `config.toml`, `hooks.json`, `AGENTS.md`, skills, plugins in the user's `CODEX_HOME` | a generated `CODEX_HOME` per turn or session |
| the project's `AGENTS.md` | `-c project_doc_max_bytes=0` |
| environment | the allowlist below |

The generated home is a temporary directory holding links to the user's
`auth.json`, `sessions/` (created when missing, so transcripts land where
`clajent.recall` reads them) and `rules/` (when it exists, so the user's
execpolicy rules still restrict commands, as they did with
`--ignore-user-config`), and an `AGENTS.md` with the house rules and then the
instructions. It is deleted, without following links, when the turn ends or the
session closes, or once the child exits when it outlives termination. Codex
writes its other state (logs, caches) inside it, and that is deleted too.

`--ignore-user-config` and `--ignore-rules` are not given: the generated home
has no `config.toml` to ignore, Codex 0.163.0 did not load the home
`AGENTS.md` with `--ignore-user-config` (see
[CODEX-OPTIONS.md](CODEX-OPTIONS.md#recipe-turns-without-user-config)), and
`--ignore-rules` would drop the user's and the project's execpolicy rules.
`codex exec` and `codex app-server` sessions get the same sealing. `:profile`
and `:ignore-user-config true` are refused, and so are `:worktree true`, since
Codex keeps managed worktrees in `CODEX_HOME` and the generated home is deleted
after the turn, and a session thread `:config` that sets
`project_doc_max_bytes`. Codex still names the cwd and time zone in its prompt;
`:keep` does not change Codex.

**Environment.** The child starts from an empty environment with these
variables copied from the parent when set: `PATH`, `HOME`, `USER`, `LOGNAME`,
`SHELL`, `LANG`, every `LC_*`, `TERM`, `TMPDIR`; the network transport
variables `HTTPS_PROXY`, `HTTP_PROXY`, `NO_PROXY`, `ALL_PROXY` (and their
lowercase forms), `NODE_EXTRA_CA_CERTS`, `SSL_CERT_FILE`, `SSL_CERT_DIR` and
`SSH_AUTH_SOCK`; the telemetry and traffic opt-outs `DO_NOT_TRACK`,
`DISABLE_TELEMETRY`, `DISABLE_ERROR_REPORTING` and
`CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC`; the provider's credential variables (Claude:
`ANTHROPIC_API_KEY`, `ANTHROPIC_AUTH_TOKEN`, `ANTHROPIC_BASE_URL`,
`CLAUDE_CODE_OAUTH_TOKEN`, `CLAUDE_CONFIG_DIR`; Codex: `OPENAI_API_KEY`,
`OPENAI_BASE_URL`, `CODEX_API_KEY`, `CODEX_CA_CERTIFICATE`); and the names in
`:env-passthrough`. When the parent sets `CLAUDE_CODE_USE_BEDROCK`, a Claude
child also gets every `AWS_*` variable, `ANTHROPIC_BEDROCK_BASE_URL` and
`CLAUDE_CODE_SKIP_BEDROCK_AUTH`; when it sets `CLAUDE_CODE_USE_VERTEX`, every
`VERTEX_REGION_*` and `CLOUDSDK_*` variable, `ANTHROPIC_VERTEX_PROJECT_ID`,
`ANTHROPIC_VERTEX_BASE_URL`, `CLOUD_ML_REGION`, `CLAUDE_CODE_SKIP_VERTEX_AUTH`,
`GOOGLE_APPLICATION_CREDENTIALS` and `GOOGLE_CLOUD_PROJECT`. Codex also gets
`CODEX_HOME`. Anything else a turn needs goes in `:env-passthrough`.

**`:keep :user-settings`** loads the user's own provider settings within a
hermetic turn: Claude gets `--setting-sources user` without
`--strict-mcp-config`, and Codex gets a link to `config.toml`. `CLAUDE.md`
files, auto-memory, Codex's home `AGENTS.md` and skills, and the environment
stay sealed.

## Results

A request with `:context` reports what the turn was given under `:context` in
its result (for sessions, in the opening facts):

```clojure
{:mode :hermetic
 :house-rules [{:path "/abs/house-rules.md" :bytes 812}
               {:path "/abs/RTK.md" :bytes 300 :imported-by "/abs/house-rules.md"}]
 :instructions [{:path "/abs/repo/AGENTS.md" :bytes 2040}]
 :keep #{}
 :env ["HOME" "LANG" "PATH" "SHELL" "TERM" "TMPDIR" "USER"]}  ; names, never values
```

`clajent.core/plan` returns the same map under `:context`, the kept variable
names under `:env`, for Claude the prompt file's text as the `:context-prompt`
artifact, and for Codex the home to generate under `:codex-home`.
`clajent.session/plan` reads the files too, and reports the sealed argv, the
same `:context`, and the launch it will make under `:launch`.

## Limits

- Sealing governs what the CLI loads, not the filesystem. A turn with read
  tools can still open `~/.claude/CLAUDE.md` or any other file it can reach.
- `claudeMdExcludes` does not apply to managed policy `CLAUDE.md` files, and
  managed settings still apply to Claude.
- `--bare` is not used: it authenticates only with an API key or an
  `apiKeyHelper` and never reads OAuth or the keychain. `--safe-mode` is not
  used either: it also turns off the hooks passed through `--settings`.
- Codex authentication comes through the linked `auth.json`. Whether Codex
  writes a refreshed token through the link or replaces the link with a new
  file has not been observed. When the home's `auth.json` is a file at cleanup
  and is newer than the user's, it is written to disk beside the user's
  `auth.json` with owner-only permissions and its own modification time, then
  renamed over it, so of two turns that both replaced the link the newer token
  is kept in either order of cleanup. A one-shot result then lists a
  `:codex-auth-restored` diagnostic, and a session's `close!` reports
  `:codex-home {:status :restored}` (otherwise `{:status :removed}`). If that
  copy fails, the home is kept and named: a `:cleanup-error` diagnostic with
  `:codex-home`, or `{:status :kept :path}` for a session. When the child
  outlives termination the home is removed once it exits, and the result names
  it in a `:codex-home-pending` diagnostic, or `{:status :pending :path}`.
  Credentials kept in a keyring by `config.toml` are not reachable from the
  generated home.
- Resuming a Codex session in a hermetic turn finds its transcript through the
  linked `sessions/`; the thread index Codex keeps in its home is not linked.

The opt-in `test:live:context` group (see [LIVE-TESTS.md](LIVE-TESTS.md))
places a marker in each ambient source and checks that an ambient turn sees
every one and a hermetic turn only the house rules marker.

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
repository's `AGENTS.md`, `CLAUDE.md`, `.claude/CLAUDE.md` and the Markdown
files under `.claude/rules` (at the repository root, then in each directory
down to the turn's, each file once) as `:instructions`, for either provider. A
file whose real path is outside the repository, such as a link to a file
elsewhere, is left out, and so is a file whose only content is `@` imports of
files already given, such as a `CLAUDE.md` holding `@AGENTS.md`. A turn's `:env-passthrough` is
the configured list followed by the variables cj reads (`XDG_CONFIG_HOME`,
`XDG_DATA_HOME`, `CJ_HOME`, `CJ_BIN`), so a `cj` command the turn runs finds
the same config and source root. `--ambient` on a recipe run, or `:mode
:ambient`, runs the turn as recipe turns ran before `:context`: Claude with
`--setting-sources project,local` and the checkout's `AGENTS.md` appended,
Codex with `--ignore-user-config`. `--user-settings` adds `:keep
:user-settings` to a hermetic turn. `cj config init` copies `~/.claude/CLAUDE.md`
to `house-rules.md` beside the config it writes when that file does not exist,
and names it under `:context` (`--no-house-rules` skips this). An `@` import in
the copy that names a file beside `~/.claude/CLAUDE.md` but none beside
`house-rules.md` is listed under `:notes`, with the absolute form to write
instead. `cj doctor` lists a `:context` it cannot use, such as a house rules
file that does not exist, under `:config :problems`.
