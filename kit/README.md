# kit

A user-level agent toolkit on clajent: one `bb.edn`, kept at
`~/.config/kit/bb.edn`, that a person runs from any directory and an agent
session reaches through an MCP server. It offers:

- **Recipes:** prepared, read-only assignments for a Claude or Codex
  subagent, run from a terminal or called by an agent as tools.
- **Delegation:** the `agent_*` tools, to start, wait on, follow up and
  interrupt subagent runs.
- **Recall:** the `recall_*` tools, to search and read earlier Claude Code and
  Codex sessions on this machine.

Projects need nothing of their own. When a project has a `bb.edn`, the kit
also offers what it provides: its `mcp` server, proxied, or its tasks marked
`:mcp/tool true`.

## Recipes

| Recipe | Runs | Does |
|---|---|---|
| `review-pr` | Claude | reviews a pull request at its head through `gh`: `review-pr --repo owner/name --pr 72` |
| `review-diff` | Claude or Codex | reviews this checkout's branch against its base, plus uncommitted changes |
| `explain` | Claude or Codex | answers a question about the project's code, citing file and line: `explain --question "..."` |
| `second-opinion` | Codex | weighs in on a plan, question or change: `second-opinion --question "..."` |
| `research` | Claude or Codex | finds something out on the web and in the project, and reports the answer with sources, gaps and confidence: `research --question "..."` |

A recipe that runs on either provider picks, for each fresh run, the one this
kit server has started fewer runs on (ties at random), so usage spreads across
both subscriptions. `--provider claude` or `--provider codex` picks one; a
follow-up (`--session`) stays on its conversation's provider, so it takes no
provider, model, effort or cwd. A run's snapshot names its provider and, when
it was picked, the candidates and why. `review-pr` runs only on Claude: a
Codex read-only sandbox has no network for `gh`.

Run one from a project directory with `bb --config ~/.config/kit/bb.edn
<recipe> ...` (an alias such as `alias kit='bb --config ~/.config/kit/bb.edn'`
helps). It prints the result, and exits nonzero when the run did not succeed.
`<recipe> --help` lists its arguments; an unknown or missing one is an error
that prints the same list. An agent calls the same recipes as tools, named
with underscores (`review_pr`). Every recipe also takes:

| Argument | Does |
|---|---|
| `provider`, `model`, `effort` | override the profile's |
| `prompt` | text appended to the recipe's prompt |
| `cwd` | the working directory (default: the project) |
| `session` | continue an earlier run's conversation instead of starting one |

All five are read-only: their profiles allow reading and nothing else.

## Other tasks

| Task | Does |
|---|---|
| `mcp` | serves the toolkit over stdio for the session's project |
| `recall-index` | brings the recall index up to date (the first run reads every session and takes minutes) |
| `plugin-install`, `plugin-uninstall`, `plugin-status` | install this kit as a Claude Code plugin and a Codex MCP server, user scope |

The session's project is `KIT_PROJECT`, else `CLAUDE_PROJECT_DIR` (Claude Code
sets it for a plugin's server), either only when it names an existing
directory, else the nearest directory up from the working directory with
`.git` or `bb.edn` (Codex starts servers in the session's directory), else the
working directory. A plugin installed before this release wrote `KIT_PROJECT`
into its `.mcp.json`; `bb plugin-install` rewrites it without.

## Install

Needs Babashka 1.13.225 or later, `claude` and or `codex`, `gh` for
`review-pr`, and for recall `zstd` (Codex compresses finished rollouts) and
the SQLite pod, `pod-sqlite`. Download the pod for your platform from its
[release](https://github.com/joshrotenberg/babashka-pod/releases/tag/pod-sqlite-v0.1.0)
(`macos-aarch64`, `macos-x86_64`, `linux-amd64`, `linux-aarch64` or
`windows-amd64`) and put it on the `PATH`:

```sh
brew install zstd
curl -fsSLO https://github.com/joshrotenberg/babashka-pod/releases/download/pod-sqlite-v0.1.0/pod-sqlite-0.1.0-macos-aarch64.zip
unzip pod-sqlite-0.1.0-macos-aarch64.zip -d ~/.local/bin
```

The kit uses `KIT_POD` when it names the pod's path, else `pod-sqlite` on the
`PATH`, else `joshrotenberg/sqlite` 0.1.0 from the Babashka pod registry,
which `bb` downloads on first use once the pod is listed there.

Then copy the kit, build the recall index once, and install the plugin:

```sh
mkdir -p ~/.config/kit
cp bb.edn agents.edn ~/.config/kit/
cd ~/.config/kit
bb recall-index
bb plugin-install
```

`plugin-install` writes the plugin to `~/.config/kit/plugin/` and changes host
state only through the hosts' commands: `claude plugin marketplace add` and
`claude plugin install` (user scope), and `codex mcp add`. Run it again after
updating clajent in `bb.edn`, since the plugin's skill comes from it. Edits to
`agents.edn` apply to the next run, because a running server re-reads it when
it changes; new or changed recipes, and new profile names in `agent_spawn`'s
schema, need a new session (or reconnecting the `kit` server). `bb
plugin-uninstall` removes all of it.

For `codex exec` with `approval_policy = "never"`, Codex also needs the kit's
tools approved, which `codex mcp add` cannot set:

```toml
[mcp_servers.kit]
default_tools_approval_mode = "approve"
```

## Adding a recipe

A recipe is a task in `bb.edn` with an `:agent/recipe` map, plus a profile in
`agents.edn` saying who runs it and what it may do. A new session picks it up
(or reconnecting the `kit` server); nothing needs reinstalling.

```clojure
;; bb.edn, under :tasks
changelog {:doc "Have a subagent draft release notes since a tag"
           :agent/recipe {:profile :changelog
                          :args {:since {:desc "the tag to start from" :require true}}
                          :prompt "Draft release notes for the commits since {{since}}: run `git log --oneline {{since}}..HEAD`, group them by feature, fix and other, one line each. Do not change anything."}
           :depends [-run-recipe]
           :task (-run-recipe)}
```

```clojure
;; agents.edn
:changelog {:provider :claude :model "haiku" :timeout-ms 300000
            :native-options {:permission-mode "dontAsk" :max-turns 10 :setting-sources []
                             :allowed-tools ["Bash(git log *)"]
                             :disallowed-tools ["Bash(git * --output*)"]}}
```

- **`:args`**: each argument's `:desc`, and `:require true` when it must be
  given. Every argument is a string. `{{name}}` in `:prompt` is replaced by
  the argument; a placeholder for an argument that was not given is an
  error, so put optional details in the shared `prompt` argument instead.
- **`:prompt`**: a self-contained assignment. The subagent sees only this,
  not the conversation that called it. Say what to read, how to report, and
  what not to do.
- **The last two lines** are the same for every recipe: they run it from a
  terminal with the command-line arguments.
- **The profile** holds the provider, model, effort, timeout and native
  options (see clajent's [CLAUDE-OPTIONS.md](../docs/CLAUDE-OPTIONS.md) and
  [CODEX-OPTIONS.md](../docs/CODEX-OPTIONS.md)). A project's `agents.edn` is
  merged over yours, profile by profile.
- **To run on either provider,** give the profile `:providers [:claude :codex]`
  and a `:claude` and a `:codex` section, each with that provider's model,
  effort and native options; shared fields such as `:timeout-ms` stay at the
  top (see `:research` in `agents.edn`). Model, effort and native options at
  the top of such a profile are an error, so one provider's settings never
  reach the other. Check that each provider can do what the recipe asks: a
  Codex read-only sandbox reads files and runs local commands, but has no
  network unless `:web-search` is on.

What keeps a recipe working when no one is watching:

- **Decide what it may do, and allow only that.** With Claude,
  `:permission-mode "dontAsk"` refuses anything not allowed instead of waiting
  for an approval no one will give, and `:allowed-tools` lists what is.
  Commands that can write behind a read-only name need deny rules: `git diff`,
  `git log` and `git show` write a file with `--output`, and `gh api` writes
  with `-X` or `-f` (see the `:review-pr` profile). With Codex, use
  `:sandbox "read-only"` and `:approval-policy "never"`.
- **Load none of the machine's settings.** `:setting-sources []` for Claude,
  `:ignore-user-config true` for Codex. A user hook that rewrites commands
  makes them miss the allow rules: rtk's turns `gh pr view` into
  `rtk gh pr view`, which `Bash(gh pr view *)` does not match. User plugins
  and MCP servers, this kit's among them, stay out too.
- **Ask for one command at a time.** Claude Code checks each part of
  `a && b`, and a `cd` out of the working directory needs an approval, so
  `dontAsk` refuses the whole command. Say so in the prompt, as the
  recipes here do.
- **Try it once by hand** from a project, with a cheap model
  (`--model haiku`), before relying on it.

To have an agent add one, ask it to; the kit's skill tells it where this
file is and what a recipe needs.
