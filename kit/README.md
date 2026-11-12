# kit

A user-level agent toolkit on clajent: one `bb.edn`, kept at
`~/.config/kit/bb.edn`, that a person runs from any directory and an agent
session reaches through an MCP server. It offers:

- **Recipes:** prepared assignments for a Claude or Codex subagent, run
  from a terminal or called by an agent as tools.
- **Delegation:** the `agent_*` tools, to start, wait on, follow up and
  interrupt subagent runs, and to see provider health.
- **Recall:** the `recall_*` tools, to search and read earlier Claude Code and
  Codex sessions on this machine.

Projects need nothing of their own. When a project has a `bb.edn`, the kit
also offers what it provides: its `mcp` server, proxied, or its tasks marked
`:mcp/tool true`.

## Recipes

| Recipe | Does |
|---|---|
| `review` | reviews one thing and reports bugs, risks and missing tests: this checkout's branch and uncommitted changes by default, or `--pr 72` (and `--repo owner/name`, default this checkout's), `--commit`, `--range main..HEAD`, `--path`, or `--subject "a plan or question"` for a second opinion |
| `design` | plans a change without making it: approach, files, steps, tests, risks and open questions: `design --goal "..."`, optionally `--paths` |
| `explain` | answers a question about the project's code, citing file and line: `explain --question "..."`, optionally `--paths` |
| `research` | finds something out on the web and in the project, and reports the answer with sources, gaps and confidence: `research --question "..."`, optionally `--paths` |
| `implement` | makes a change in its own git worktree, checks it, and commits it when the run succeeds: `implement --task "..."`, optionally `--paths`, `--check "bb test"`, `--branch` and `--base` |

They cover the common jobs; for anything else, `agent_spawn` takes a prompt
and a profile. A target such as `--pr` or `--commit` picks what `review`
looks at; give at most one.

Every recipe runs on Claude or Codex, except `review --pr`, which runs on
Claude because a Codex read-only sandbox has no network for `gh`, and
`research`, which runs on Claude because it fetches pages and Codex cannot
confine reads. For each fresh run,
`review` picks the provider that is not the one calling it (Claude Code or
Codex), so a review is not anchored on the author's model; the others pick the
one this kit server has started fewer runs on (ties at random), so usage
spreads across both subscriptions. The caller is `KIT_HOST` (`claude`, `codex`
or `none`), else Claude when Claude Code's environment (`CLAUDECODE` or
`CLAUDE_PROJECT_DIR`) is set, else Codex when serving MCP, else none, as in a
terminal outside Claude Code, where `review` balances too. `--provider claude` or `--provider codex` picks one; a
follow-up (`--session`) stays on its conversation's provider, so it takes no
provider, model, effort, cwd or affinity. A run's snapshot names its provider and, when
it was picked, the candidates and why.

Picking also follows provider health. A run that fails at the provider's usage
limit marks it until the limit resets (30 minutes when the provider names no
time), and one that fails rate limited or overloaded marks it for 2 minutes; a
later successful run clears the mark. A marked provider is skipped, or used
only when nothing else is left, and the snapshot's selection says so. Asking
for a provider at its usage limit, by `--provider`, a one-provider recipe or a
follow-up, fails at once with the reset time. The `agent_status` tool shows
each provider's health and the affinity lanes. Marks are kept in the store, so
every session sees them.

Run one from a project directory with `bb --config ~/.config/kit/bb.edn
<recipe> ...` (an alias such as `alias kit='bb --config ~/.config/kit/bb.edn'`
helps). It prints the result, and exits nonzero when the run did not succeed.
`<recipe> --help` lists its arguments; an unknown or missing one is an error
that prints the same list. An agent calls the same recipes as tools, named
with underscores. Every recipe also takes:

| Argument | Does |
|---|---|
| `provider`, `model`, `effort` | override the profile's |
| `prompt` | text appended to the recipe's prompt |
| `cwd` | the working directory (default: the project) |
| `session` | continue an earlier run's conversation instead of starting one |
| `affinity` | a lane name: keep using one conversation for related runs (below) |

`review`, `design`, `explain` and `research` are read-only. On Claude their
file tools read only the working directory, and the commands they run (git)
are sandboxed so they cannot read your home directory; files under /tmp and
the temp directories are still readable to those commands. On Codex the
read-only sandbox blocks writes but can read any file you can, so pass
`--provider claude` when that matters.
`implement` changes files, in a worktree of its own (below).

### implement

`implement` runs in a new git worktree beside the repository, at
`REPO.worktrees/<branch>` (a `/` in the branch becomes `-`), on a new
branch: `--branch`, default
`agent/<session>`, from `--base`, default the checkout's `HEAD`. An existing
branch or directory is an error. The subagent edits and checks; it does not
commit. When the run succeeds and changed something, the kit commits it all
as the repository's user, hooks included, with the subagent's
`commit_message`, without attribution trailers. A run that fails, or that
reports its checks did not pass, leaves its changes uncommitted and makes
`implement` exit nonzero; a follow-up can finish it. That report is the
subagent's own. The result
names the worktree, the branch, the commit, and whether uncommitted changes
remain; from a terminal, a line on stderr says the same.

A follow-up (`--session`) runs in the same worktree and commits again. The
worktree and branch are kept: review the branch, merge or cherry-pick it, then
remove them with `worktrees --remove <branch>`. Git refuses a worktree with
uncommitted changes, and a branch it sees as unmerged is kept, as a
squash-merged one is; the task prints the command to delete it.

Commands run in each provider's OS sandbox: they can write only in the
worktree and the temp directory, and have no outbound network. A check that
downloads dependencies fails; the prompt asks the subagent to say so rather
than work around it. On Claude the Edit and Write tools are limited to the
worktree, and `git commit`, `push`, `checkout` and `switch` are refused; on
Codex the sandbox is `workspace-write`.

Claude's sandbox may also write the temp directory the JVM and Babashka
use. On macOS that is the per-user directory under `/private/var/folders`,
not the `$TMPDIR` the sandbox sets. The kit adds it when it starts, as a
layer between your `agents.edn` and the project's. It also points the Clojure
CLI's cache there (`CLJ_CACHE`), so checks such as `bb test` run. On a fresh
machine Babashka or the Clojure CLI may also need to write its own files under
the home directory on first use (tools and configuration, for example
`~/.deps.clj` or `~/.clojure`), which the sandbox does not allow; run `bb`
once in the project outside the sandbox first.

Checks cannot listen on ports, so tests that start a server fail. To allow
it for a project, add this to that project's `agents.edn` (or to yours, for
every project):

```clojure
{:implement {:claude {:native-options {:settings {"sandbox" {"network" {"allowLocalBinding" true}}}}}}}
```

On macOS this setting also lets commands listen on any interface, where
other machines can reach them, and connect to every service on localhost,
such as a database or a debugger; one that needs no authentication can then
act for the command outside the sandbox. Claude Code has no setting that
limits it to loopback.

### Affinity lanes

Runs with the same `affinity`, profile and working directory share a lane: a
new run continues the lane's conversation instead of starting one, so related
questions build on what it already read. A fresh conversation starts, and
takes over the lane, when the last one is over 120000 tokens of context, when
its size is unknown, or when the run is set up differently. When the lane's
conversation is still running, the new run starts its own alongside and the
lane keeps the old one. A run's snapshot says which happened (`started`,
`followed`, `rolled` or `parallel`) and why. `agent_spawn` takes `affinity`
too, and `affinity_max_context_tokens` to change the limit for that spawn.

Lanes are kept in the store (below), so they last across sessions, and a
lane started in one session, or from a terminal, continues in another.

### Runs, sessions and the store

Every kit server, one per Claude Code or Codex session, and every recipe run
from a terminal keeps its runs, sessions and lanes in one SQLite file:
`KIT_STORE_DB`, else `runs.db` next to the kit's `bb.edn`. So:

- Run and session ids are unique across them, and `agent_inspect`,
  `agent_wait` and `agent_follow_up` (or a recipe's `session`) work on runs and
  sessions another session started, including ones that have ended. A
  session still runs in its own directory, so it can be followed up only from
  a session whose project contains it.
- A session running in one is busy in all of them; a follow-up there is
  refused, and an affinity spawn runs alongside.
- A run whose server exited before it finished reads as finished with outcome
  `lost`. A run can be interrupted only from the server running it.

The store holds subagent output, so only its owner may read it (0600, like the
recall index). Runs that finished more than 30 days ago are removed when a
kit server starts; sessions and lanes stay. When it cannot be opened (no
pod, say), the kit says so on stderr and keeps runs in memory, as before.

A run started by a recipe, from a terminal or as a tool, records it in its
snapshot as `:recipe {:name "review" :target "pr"}`. `:target` is the
target the arguments chose (`"default"` when none was given), not its value,
and is left out for a recipe without targets. A follow-up records the
recipe it came through; `agent_spawn` and `agent_follow_up` record none.
Runs from before this release have none. A store made by an earlier release
gains the column when a kit server opens it.

## Other tasks

| Task | Does |
|---|---|
| `mcp` | serves the toolkit over stdio for the session's project |
| `install` | installs or updates the kit from a clajent checkout, keeping your edits (see Install) |
| `worktrees` | lists this project's worktrees under `REPO.worktrees/`; `worktrees --remove BRANCH` removes one and its branch, as far as git allows |
| `recall-index` | brings the recall index up to date (the first run reads every session and takes minutes) |
| `plugin-install`, `plugin-uninstall`, `plugin-status` | install this kit as a plugin for Claude Code and for Codex (its MCP server and its skills), user scope |

The session's project is `KIT_PROJECT`, else `CLAUDE_PROJECT_DIR` (Claude Code
sets it for a plugin's server), either only when it names an existing
directory, else the nearest directory up from the working directory with
`.git` or `bb.edn` (Codex starts servers in the session's directory), else the
working directory. A plugin installed before this release wrote `KIT_PROJECT`
into its `.mcp.json`; `bb plugin-install` rewrites it without.

## Install

Needs Babashka 1.13.225 or later, `claude` and or `codex`, `gh` for
`review --pr`, for recall `zstd` (Codex compresses finished rollouts), and for
recall and the run store the SQLite pod, `pod-sqlite`. Download the pod for your platform from its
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

Then, from a clajent checkout, install the kit and its plugin and build the
recall index once:

```sh
bb --config kit/bb.edn install
cd ~/.config/kit
bb recall-index
```

`install` copies `bb.edn`, `agents.edn` and `skills/` to `KIT_HOME`, default
`~/.config/kit`, and runs `plugin-install` there.

### Updating

Update your checkout and run `bb --config kit/bb.edn install` again. Edit the
installed kit as you like: `install` keeps the last release it installed under
`.kit-install/` and merges your changes with the new release, file by file.
Files you added are left alone. A file the release no longer ships is removed
only if you never edited it, and a file you removed stays removed.

When your changes and the release touch the same lines, or a merged `.edn`
file no longer parses, `install` changes no installed file, writes
`<file>.merge` beside each one with conflict markers, and exits nonzero. Fix
each `.merge` file and move it over the file, or delete it to keep the file as
it is, then run `install` again.

An install from before `install` existed has no record of its release. A file
that matches a version in your checkout's history is updated; one that matches
none is treated as a conflict.

`plugin-install` writes one plugin directory, `~/.config/kit/plugin/`, for both
hosts, and changes host state only through the hosts' commands: `claude plugin
marketplace add` and `claude plugin install` (user scope), and `codex plugin
marketplace add` and `codex plugin add`. Run it again after editing a skill or
updating clajent in `bb.edn`: the plugin's version is a hash of its files, so
a second run updates the installed plugin in place (`claude plugin update`,
`codex plugin add`) and keeps it enabled or disabled as it was. It prints, for
each host, whether the plugin was installed, updated or already current. Edits to
`agents.edn` apply to the next run, because a running server re-reads it when
it changes; a follow-up (`--session`) keeps the settings and provider its
session started with, so a change to a profile applies to new sessions only;
new or changed recipes, and new profile names in `agent_spawn`'s
schema, need a new session (or reconnecting the `kit` server). `bb
plugin-uninstall` removes all of it.

In Codex the plugin's tools work under `codex exec` with
`approval_policy = "never"` too; no extra configuration is needed.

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
  error. For an optional argument, put its text in a section:
  `{{#paths}}Start from {{paths}}.{{/paths}}` is kept only when `paths` is
  given, and `{{^paths}}...{{/paths}}` only when it is not.
- **`:targets`**: for a recipe that looks at one of several things, as
  `review` does. Each target is one of `:args`, with its own `:prompt` (put
  before the recipe's), optionally its own `:profile`, and `:with`, the
  arguments that only go with it; `:default` applies when none is given. A
  caller gives at most one. See `review` in `bb.edn`.
- **`:prompt`**: a self-contained assignment. The subagent sees only this,
  not the conversation that called it. Say what to read, how to report, and
  what not to do.
- **The last two lines** are the same for every recipe: they run it from a
  terminal with the command-line arguments.
- **The profile** holds the provider, model, effort, timeout and native
  options (see clajent's [CLAUDE-OPTIONS.md](../docs/CLAUDE-OPTIONS.md) and
  [CODEX-OPTIONS.md](../docs/CODEX-OPTIONS.md)). A project's `agents.edn` is
  merged over yours, profile by profile, and layers merge key by key: a
  value in a later layer replaces the earlier one (a vector such as
  `:allowed-tools` is replaced whole), except a Codex `:config-overrides`
  vector, which is appended to the earlier layers' so a layer adds to them
  instead of dropping them; a later override replaces an earlier one for the
  same or an overlapping key (`a.b` and `a.b.c`).
- **To run on either provider,** give the profile `:providers [:claude :codex]`
  and a `:claude` and a `:codex` section, each with that provider's model,
  effort and native options; shared fields such as `:timeout-ms` stay at the
  top (see `:explain` in `agents.edn`). Model, effort and native options at
  the top of such a profile are an error, so one provider's settings never
  reach the other. Check that each provider can do what the recipe asks: a
  Codex read-only sandbox reads files and runs local commands, but has no
  network unless `:web-search` is on.

What keeps a recipe working when no one is watching:

- **Decide what it may do, and allow only that.** With Claude,
  `:permission-mode "dontAsk"` refuses anything not allowed instead of waiting
  for an approval no one will give, and `:allowed-tools` lists what is. Give
  read tools a path, as in `Read(./**)`: a bare `Read`, `Grep` or `Glob` reads
  anywhere.
  Commands that can write behind a read-only name need deny rules: `git diff`,
  `git log` and `git show` write a file with `--output`, and `gh api` can
  write, which is why `:review-pr` does not allow it. A deny rule matches the
  command text, so it cannot cover every spelling of a flag (a flag first,
  clustered short flags such as `-iXPUT`); when a command can write, do not
  allow it rather than trying to deny its write forms. With Codex, use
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

To have an agent add one, ask it to; the kit's `kit-recipes` skill tells it
where this file is and what a recipe needs.
