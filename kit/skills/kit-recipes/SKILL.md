---
name: kit-recipes
description: Use when the user asks to add, change or remove a kit recipe or profile, or asks how kit recipes work. Covers where recipes and profiles live, their shape, running on Claude or Codex, and what keeps a recipe working unattended.
---

# kit recipes

Recipes live in the kit, `{{kit}}`, and their profiles in `agents.edn` next to
it. A project's own `agents.edn` is merged over those, profile by profile.

## A recipe

A task with an `:agent/recipe` map, followed by the same two lines every
recipe has. Copy an existing one:

```clojure
changelog {:doc "Have a subagent draft release notes since a tag"
           :agent/recipe {:profile :changelog
                          :args {:since {:desc "the tag to start from" :require true}}
                          :prompt "Draft release notes for the commits since {{since}}: run `git log --oneline {{since}}..HEAD`, group them by feature, fix and other, one line each. Do not change anything."}
           :depends [-run-recipe]
           :task (-run-recipe)}
```

- `:args`: each argument's `:desc`, and `:require true` when it must be given.
  Every value is a string. `{{arg}}` in `:prompt` is replaced by the argument.
- `:prompt`: a self-contained assignment. The subagent sees only this. Say
  what to read, how to report, and what not to do.
- Optional arguments: `{{#paths}}Start from {{paths}}.{{/paths}}` is kept
  only when `paths` is given; `{{^paths}}...{{/paths}}` only when it is not.
- `:targets`: when a recipe looks at one of several things, each target is
  one of its `:args` with its own `:prompt` (put before the recipe's),
  optional `:profile`, and `:with` (arguments that only go with it);
  `:default` applies when none is given. `review` in the kit's `bb.edn` is the
  example.
- `:worktree true`: for a recipe that changes files. Each run gets a new git
  worktree and branch, takes `branch` and `base`, and has its changes
  committed when it succeeds. Its profile sets `:worktree true` too, and an
  `:output-schema` asking for a `commit_message`. `implement` is the example.
- `:doc` becomes the tool's description and the first line of `--help`.

## A profile

One provider, flat:

```clojure
:changelog {:provider :claude :model "haiku" :timeout-ms 300000
            :native-options {:permission-mode "dontAsk" :max-turns 10 :setting-sources []
                             :allowed-tools ["Bash(git log *)"]
                             :disallowed-tools ["Bash(git * --output*)"]}}
```

Either provider, with a section each; shared fields such as `:timeout-ms` stay
at the top, and model, effort and native options go only in the sections:

```clojure
:changelog {:providers [:claude :codex] :timeout-ms 300000
            :claude {:model "haiku"
                     :native-options {:permission-mode "dontAsk" :max-turns 10 :setting-sources []
                                      :allowed-tools ["Bash(git log *)"]}}
            :codex {:effort "low"
                    :native-options {:sandbox "read-only" :approval-policy "never" :ignore-user-config true}}}
```

## What keeps a recipe working unattended

- **Allow only what it needs.** For Claude, `:permission-mode "dontAsk"`
  refuses anything not in `:allowed-tools`. Give read tools a path, as in
  `Read(./**)`: a bare `Read`, `Grep` or `Glob` reads anywhere. Deny write
  flags on read commands: `git diff`, `git log` and `git show` write a file
  with `--output`. A deny rule matches the command text, so it cannot cover
  every spelling of a flag (a flag first, clustered short flags such as
  `-iXPUT`); when a command can write, as `gh api` can, do not allow it. For
  Codex, use `:sandbox "read-only"` and
  `:approval-policy "never"`. A recipe that writes, as `implement` does, runs
  in a worktree with Claude's sandbox on (`allowUnsandboxedCommands false`),
  Edit and Write limited to `./**`, and Codex's `workspace-write`; see the
  `:implement` profile.
- **Load none of the machine's settings.** `:setting-sources []` for Claude,
  `:ignore-user-config true` for Codex. A user hook that rewrites commands
  (rtk's turns `gh pr view` into `rtk gh pr view`) stops them matching the
  allow rules.
- **Network.** A Codex read-only sandbox has no network unless `:web-search` is
  on, so recipes that call `gh` or an API run on Claude. Where an organization
  forces Claude's sandbox on, list tools that need TLS (`gh *`) in
  `:settings {"sandbox" {"excludedCommands" [...]}}`.
- **One command at a time.** Ask for it in the prompt: Claude Code checks each
  part of `a && b`, and a `cd` out of the working directory needs an approval,
  so `dontAsk` refuses the whole command.

## After a change

- Edits to `agents.edn` apply to the next run. A new or changed recipe needs a
  new session, or reconnecting the `{{name}}` server.
- Try it once from a terminal with a cheap model:
  `bb --config {{kit}} changelog --since v1.0 --model haiku`, and
  `bb --config {{kit}} changelog --help`.
- Edits here survive updates: `bb --config kit/bb.edn install` from a clajent
  checkout merges them with the new release. If it reports a conflict, fix the
  `<file>.merge` beside the file and move it over the file, or delete it to
  keep the file as it is, and run it again.
- The kit's README, in clajent's `kit/` directory, has more detail.
