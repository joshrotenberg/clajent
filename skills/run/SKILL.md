---
name: run
description: Writing cj recipes. The file format, :cj/args, how layers resolve, shared user.* and project.* library code, and moving a recipe between layers.
---

# Writing recipes

A recipe is one Clojure file, `recipes/NAME.clj`, in a layer root. `NAME` is
what `cj run NAME` uses. The first form is an `ns` with a docstring; its first
line is the description `cj run` lists. cj reads that form without evaluating
it.

```clojure
;; .cj/recipes/open-prs.clj
(ns open-prs
  "Open PRs in this repository as number and title.

  Reads with gh; changes nothing."
  {:cj/args [{:name :limit :type :int :default 30 :doc "Most PRs to list"}
             {:name :author :type :string :doc "Only PRs by this login"}]
   :cj/examples ["cj run open-prs" "cj run open-prs --limit 5"]}
  (:require [clajent.gh :as gh]))

(defn -main [{:keys [limit author]}]
  (cond->> (gh/pr-list {:cwd (System/getProperty "user.dir") :limit limit
                        :fields ["number" "title" "author"]})
    author (filter #(= author (get-in % ["author" "login"])))
    true (mapv #(select-keys % ["number" "title"]))))
```

`-main` returns data; cj prints it as EDN, and nil prints nothing. Throw
`ex-info` with a message and a `:kind` to fail with exit status 1. The working
directory is the directory `cj` was run from.

A recipe whose work ran but failed signals it in its returned map. `cj run`
prints the result, then exits 1 with `cj: recipe reported :status :failed` (or
`:ok? false`) on stderr when the result is a map with `:status` in
`#{:failed :cancelled :timed-out}` or `:ok? false`. Other failure-like statuses
some library results carry (`:error`, `:rejected`) do not count; map them to
`:status :failed` or `:ok? false` in the recipe. Any other result, including
nil and non-map values, exits 0. An exception also exits 1 but prints its
message instead, so callers can tell the two apart. A recipe that prints its
own output, such as CSV, returns `(vary-meta result assoc :cj/printed true)`:
`cj run`, `cj eval` and `cj resume` do not print the result, and `cj run` and
`cj resume` still exit 1 when it failed. In nREPL, `run-recipe` returns it
like any other result.

## Arguments

`:cj/args` in the ns attribute map is a vector of argument maps, so positional
order is explicit:

| Key | Meaning |
|---|---|
| `:name` | Keyword; the key in the options map and the flag name (`--name`) |
| `:type` | `:string` (default), `:int`, `:number` (a decimal, as a double), `:keyword`, or `:boolean` |
| `:positional` | Filled from bare arguments, in vector order |
| `:rest` | On the last positional: collects the remaining bare arguments, and each `--name VALUE`, into a vector (`NAME...`) |
| `:required` | Fail when not given |
| `:default` | Value when not given |
| `:doc` | One line for the argument table |

`:boolean` arguments are flags (`--dry-run`). Others take a value
(`--repo owner/name` or `--repo=owner/name`); positional arguments may also be
given by flag. cj parses and checks arguments before loading the recipe, so a
bad call fails fast without loading its dependencies. Unknown flags, missing
required arguments, extra positionals and values that do not parse fail with
`:kind :invalid-input` naming the argument. `-main` is called with one keyword
map, defaults applied.

Without `:cj/args` or `:cj/tier`, cj calls `(apply -main args)` with the raw
strings.

A recipe that runs an agent should ask for a model tier rather than a provider:
declare `:cj/tier :default` (or `:fast`, `:strong`, any name) in the attribute
map. cj then accepts `--tier` without it being in `:cj/args` and passes `:tier`
in the map, already resolved from `--tier`, the config's `:recipes NAME :tier`,
and `:cj/tier`. In `-main`, `(clajent.cli.config/tier tier {:provider provider
:model model})` returns `{:provider ... :model ...}` to merge into the
`agent/run!` request; `cj skills cj` covers tiers and `cj.edn`.

Built-in recipe turns are hermetic: no ambient context from the machine, with
the house rules from the user's `cj.edn` `:context` and the repository's
`AGENTS.md`, `CLAUDE.md` and `.claude/CLAUDE.md` given explicitly. A recipe
that runs its own turn gets the same with `(clajent.cli.config/turn-context
cwd {:ambient ambient})` as the request's `:context` and the
`:provider-options` of `(clajent.cli.config/isolation provider cwd context
user-settings)` merged into its options; a request without `:context` runs
with the machine's ambient context. See `docs/CONTEXT-HERMETICITY.md`.

`:cj/capabilities` in the attribute map grants what the recipe's turns may
do: a literal set of `:read`, `:web` and `:edit`, every capability its turns
use. A turn has one of the sets in `clajent.cli.turn/capability-table`: `#{}`
(no tools), `#{:read}`, `#{:web}`, `#{:read :web}` or `#{:edit}` (a worktree
turn, as `clajent.cli.turn/run-turn!` runs it). `cj run` refuses any other
declaration with `:invalid-recipe` before loading the recipe, and while the
recipe loads and runs, `capability-options`, `capability-handlers` and
`run-turn!` throw `:capability-denied` for a set the declaration does not
cover. A recipe without `:cj/capabilities` is not checked. `cj doc NAME`
shows it and `cj doctor` lists it.
`(clajent.cli.turn/declared-capabilities *ns*)` returns the set as the recipe
loads, for a recipe whose turns all have it.
`(clajent.cli.turn/capability-options caps {:claude {:max-turns 30}})` maps
each provider to the options that grant them, with the recipe's own, which
may only tune the turn (`clajent.cli.turn/tuning-keys`), and
`(clajent.cli.turn/capability-handlers caps)` gives the turn hooks to pass to
`clajent.cli.hooks/run!` (`[:deny-writes]` without `:edit`). Call it as the
turn runs, so the grant is checked then. Merge the provider's options after
the tier's with `(clajent.cli.turn/merge-options (:provider-options fragment)
(provider-options provider) ...)`, so a tier cannot loosen them and Codex
features the fragment disables stay disabled (`merge` would replace its
`:disabled-features` with the set's), and put the set in the result's
`:context` as `:capabilities`, as the built-ins do.

`:cj/durable true` in the attribute map makes every `cj run` of the recipe a
durable run, as `--durable` does for any recipe (see Durable runs in
`cj skills cj`). In `-main`, `(clajent.cli.runs/context)` is the run's
`clajent.durable` context, or nil when the run is not durable. On it,
`task/run!`, `task/agent!` and `task/process!` steps are memoized by key,
including those that `task/map!` calls (`task/map!` itself is not a step), and
`clajent.durable/gate!` asks a question that `cj respond` answers.
`(clajent.cli.runs/step KEY f)` calls `f` as a step when there is a context and
calls it directly when there is not. Inside `f`, `(clajent.cli.runs/retry?)` is
true when an earlier attempt started the step and did not complete it, so `f`
can finish or undo what that attempt left half done. `cj resume ID` calls
`-main` again with the same arguments; code outside steps runs again and must
be safe to repeat. The result is realized inside the run, lazy seqs included,
and journaled when it is plain EDN; `cj resume` of a completed run prints it
without calling `-main`. `work-issues` chooses its issues in one step, makes
each worktree in another and runs each issue as another.

`:cj/examples` is a vector of command lines. `cj doc NAME` and
`cj run NAME --help` print the docstring, a usage line, the argument table and
the examples.

## Layers

| Layer | Recipes directory |
|---|---|
| built-in | `recipes/` in the clajent installation |
| user | `~/.config/cj/recipes/` (or `$XDG_CONFIG_HOME/cj/recipes/`) |
| project | `.cj/recipes/` in the current directory |

Project beats user beats built-in for the same name. `cj run --all` lists every
layer's recipes with paths and what shadows them.

A project's `.cj/` is code and config you run, like its `bb.edn` tasks or a
Makefile: `cj run NAME` in a checkout runs that checkout's recipe if it has one,
and its `cj.edn` can change tiers. Check `cj run --all` and `cj config --origin`
in a repository you do not trust. Tiers cannot loosen a recipe's tools or
sandbox; they may only set model tuning options.

A recipe usually starts in a project's `.cj/recipes/`. When it is useful across
repositories, copy the file to `~/.config/cj/recipes/`; nothing in it should
depend on the project beyond the working directory, and `project.*` code it
requires moves to `user.*` in `~/.config/cj/src/`. When it belongs with
clajent, move it to `recipes/` in the clajent repository and add a test.
Delete the lower copy once the higher one is in place, or `cj run --all` shows
both.

`cj promote NAME` does this. From the project layer it copies the recipe to
`~/.config/cj/recipes/` and each `project.*` namespace it requires, directly or
through other `project.*` code, from `.cj/src/project/` to
`~/.config/cj/src/user/`, renaming `project.X` to `user.X` in every copied
file. From the user layer, run inside a clajent checkout, it copies the recipe
to `recipes/` and refuses when it requires `user.*` or `project.*` code. It
refuses when a target already exists with other content, never deletes the
source, and prints the plan as EDN: `:files`, `:renames`, `:remove` (the
command that deletes the lower copy) and `:unrewritten`, the lines it could not
rewrite, such as a `requiring-resolve` of a computed name; for built-in this
includes lines that name `user.*` or `project.*` code. `--dry-run` writes
nothing; `--to user|built-in` picks the target layer.

## Copying and reusing built-in recipes

The built-in recipes are starting points. For a first recipe that runs an
agent, start from `ask`: one read-only turn with a prompt, an output schema
and read-only provider options, in a short commented file
(`cj copy ask --as NAME`). To change what one does in a project, copy it and
edit the copy:

```bash
cj copy review-pr                      # .cj/recipes/review-pr.clj, shadows the built-in
cj copy review-pr --as house-review    # a new recipe beside the built-in
cj copy work-issue --to user           # ~/.config/cj/recipes/work-issue.clj
```

`cj copy NAME` copies the recipe from the highest layer below the target that
has it (user, else built-in, for `--to project`; built-in for `--to user`). It
renames the ns to `cj.project.NEW` or `cj.user.NEW` (`NEW` is `--as`, default
`NAME`) and keeps the docstring, `:cj/args`, `:cj/tier`, `:cj/capabilities`
and `:cj/examples`.
It refuses to overwrite a file with other content and prints the plan as EDN,
like `cj promote`: `:files`, `:renames`, `:unrewritten`, and `:shadows` with a
`:note` when the copy hides a recipe of the same name. `--dry-run` writes
nothing. Commit a project copy so the team gets the same behavior.

To keep a built-in's behavior and add to it, require its namespace instead of
copying it. Built-in recipes are not on the classpath; `cj run` loads each
`cj.recipes.NAME` a recipe requires from the built-in `recipes/NAME.clj` first.
`cj eval` and `cj doc` do not. Functions meant for reuse:

| Namespace | Functions |
|---|---|
| `cj.recipes.review-pr` | `prompt`, `schema`, `normalize-review`, `capabilities`, `provider-options`, `turn-handlers`, `prepare-diff`, `check-diff!` |
| `cj.recipes.work-issue` | `prompt`, `comments-section`, `issue-view`, `default-branch`, `slug`, `work!` |
| `cj.recipes.address-review` | `prompt`, `schema`, `read-review`, `check-repository!`, `check-head!`, `select-findings`, `addressed`, `pr-worktree!`, `check-branch!`, `discard!` |
| `cj.recipes.fix-ci` | `prompt`, `select-checks`, `read-logs`, `tail`, `fix!` |

In `cj.recipes.address-review`, `read-review` reads and checks a review packet
(a saved `review-pr` result or another review's findings in the same shape;
`cj doc address-review` describes it), `check-repository!` refuses a packet
whose `:repo` is not the repository of a PR view, and `check-head!` returns
the packet's `:head-status` against the PR's head commit, refusing a stale
packet with `:kind :stale-review` unless told to allow it. `select-findings`
takes the review's findings, the severities, the `--skip` texts and the
`--skip-finding` numbers, and returns
`{:selected [{:number N :finding F}] :skipped [...]}`, where N is the
finding's 1-based number in the review. `prompt` and `addressed` take the
`:selected` entries and refuse any other shape with `:invalid-input`. Each
`addressed` entry is `{:number N :finding F :status S :note "..."}`; `brief`
turns one into `{:number N :file "..." :line L :status S :note "..."}`, the
form the recipe prints without `--full`.
`pr-worktree!` finds or makes the worktree of a PR's head branch,
`check-branch!` refuses one whose HEAD is not the PR's head commit, and
`discard!` removes a worktree `pr-worktree!` made; `fix-ci` runs its turn
with them. In `cj.recipes.fix-ci`, `select-checks` takes `gh pr checks`'
checks and the `--check` names and returns `{:selected [...] :warnings [...]}`,
and `read-logs` reads the selected checks' logs, each cut with `tail`.

The editing turn the work recipes share is library code, `clajent.cli.turn`:
`run-turn!` (tier fallback, the hermetic `:context` or `--ambient`, the
Stop gate, budgets), `checks-instruction`, `check-recipe?`, `check-provider!`,
`check-clean!`, `budget` and `with-budget`. `clajent.cli.diff` prepares a PR
diff for a prompt. `cj doc clajent.cli.turn` lists them.

## Library code

Code shared by several recipes goes in a source root rather than being copied
into each recipe. `cj run`, `cj eval` and `cj doc` add the roots that exist to
the classpath before loading anything:

| Layer | Source root | Namespaces |
|---|---|---|
| user | `~/.config/cj/src/` (or `$XDG_CONFIG_HOME/cj/src/`) | `user.*`, files under `src/user/` |
| project | `.cj/src/` in the current directory | `project.*`, files under `src/project/` |

```clojure
;; .cj/src/project/gh_helpers.clj
(ns project.gh-helpers "Helpers for this repository's recipes.")

;; .cj/recipes/triage.clj
(ns triage "..." (:require [project.gh-helpers :as h] [user.prompts :as p]))
```

`cj eval '(require (quote project.gh-helpers)) ...'`, `cj doc project.gh-helpers`
and `cj doc user.prompts/review` resolve them the same way. The prefixes keep
the two roots from shadowing each other.

Project code must not require `user.*`: a user root exists only on one machine,
so the project would not run anywhere else. Move what the project needs into
`project.*`. `cj doctor` reads ns forms without evaluating them and lists, under
`:warnings`, `:project-requires-user` for each project recipe or source file
that does, and `:wrong-prefix` for each file in a root outside its prefix
directory. `:src` shows each root's path and whether it exists.

## Checklist

- The docstring's first line says what it does and whether it changes anything.
- Pass an absolute `:cwd` to every library call.
- Return plain data; keep GitHub's string keys as they come.
- Use `cj doc clajent.NS` to find library functions; `cj skills examples` has
  common patterns.
