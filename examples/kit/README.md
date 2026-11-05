# A user-level kit

`bb.edn` here is a personal agent toolkit: one file, kept at
`~/.config/kit/bb.edn`, that an agent session reaches through an MCP server
and a person runs from any directory. Projects need nothing of their own.

| Task | Does |
|---|---|
| `mcp` | serves the toolkit over stdio for the session's project: the agent tools (`agent_*`), session recall (`recall_*`), the recipes, and what the project's own `bb.edn` offers (its `mcp` server, proxied, or its tasks marked `:mcp/tool true`) |
| `review-pr` | a recipe: `review-pr --repo owner/name --pr 72 [--model ...] [--prompt "also check X"]`, also offered to agents as the `review_pr` tool |
| `recall-index` | brings the recall index up to date (the first run reads every session and takes minutes) |
| `plugin-install`, `plugin-uninstall`, `plugin-status` | install this kit as a Claude Code plugin and a Codex MCP server, user scope |

The session's project is `KIT_PROJECT`, else `CLAUDE_PROJECT_DIR` (Claude Code
sets it for a plugin's server), else the nearest directory up from the working
directory with `.git` or `bb.edn` (Codex starts servers in the session's
directory). Profiles are `agents.edn` next to this file, with a project's
`agents.edn` merged over them.

## Install

Needs Babashka 1.13.225 or later, `claude` and or `codex`, `zstd` (Codex
compresses finished rollouts), and `pod-sqlite` on the `PATH` for recall:

```sh
brew install zstd
cargo install --git https://github.com/joshrotenberg/babashka-pod pod-sqlite
```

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
editing anything that changes the plugin; editing tasks, recipes or profiles
only needs a new session. `bb plugin-uninstall` removes all of it.

For `codex exec` with `approval_policy = "never"`, Codex also needs the kit's
tools approved, which `codex mcp add` cannot set:

```toml
[mcp_servers.kit]
default_tools_approval_mode = "approve"
```

## Recipes

A recipe is a task with an `:agent/recipe` map: arguments, a prompt template
and a profile. The task runs it from a command line, and the `mcp` task offers
it as a tool on the session's agent engine. Every recipe also takes
`provider`, `model`, `effort`, `cwd`, `prompt` (appended) and `session`
(continue an earlier run). See `clajent.mcp.recipe`.
