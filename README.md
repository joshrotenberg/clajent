# clajent

clajent is a Clojure library for running the `claude` and `codex` CLIs as
subagents, with Git, GitHub, HTTP, subprocesses, tasks, and history as plain data. It
runs on Babashka and on the JVM. `cj` is its command-line entry point: it runs
recipes (Clojure programs over the library) and serves skills (guidance for
agents), and installs a plugin so Claude Code and Codex can use both.

Reasoning and agent tools stay in the installed CLIs. clajent starts them,
passes explicit requests, and returns their results as EDN; it does not change
their login, configuration, or permissions.

## cj

`cj` is the command-line entry point. It needs Babashka; `bbin` installs it from
the `cj/` directory of a clajent checkout.

```sh
brew install borkdude/brew/babashka babashka/brew/bbin
git clone https://github.com/joshrotenberg/clajent.git
bbin install clajent/cj --as cj
cj init        # register the cj plugin with Claude Code and Codex
cj doctor      # check tools on PATH, provider sign-in, plugin state and config
cj config init # choose which CLI and models recipes use
```

From a checkout, `cj/bin/cj` runs the same command. To put that on PATH, link
it from the checkout's root:

```sh
ln -s "$PWD/cj/bin/cj" ~/.local/bin/cj
```

`cj/bin/cj` runs `bb --config <checkout>/cj/bb.edn` directly and writes no
temporary file, so it also works inside sandboxed shells such as Claude Code's Bash sandbox,
where the launcher bbin generates fails (it writes its deps EDN to
`java.io.tmpdir`).

When `cj` on PATH is bbin's launcher for the same source root (the checkout's
`cj/`), `cj init` overwrites it with a bash launcher that runs
`exec bb --config '<root>/bb.edn' -m clajent.cli "$@"`, as `cj/bin/cj` does, and
reports the change under `:launcher` (`--dry-run` shows it without writing). It
does the same for the launcher it wrote for a checkout before cj moved into
`cj/`, which ran the checkout's top-level `bb.edn`. It leaves any other launcher
alone, such as a symlink to a checkout's `cj/bin/cj`; a symlink to the old
`bin/cj` no longer resolves and has to be made again. A
later `bbin install` or upgrade restores bbin's launcher until `cj init` runs
again, and `bbin ls` may no longer list cj.

Before `cj init` has replaced it, bbin's launcher runs inside a sandbox when
Java's temp directory points at `$TMPDIR`:

```sh
bb -Djava.io.tmpdir="$TMPDIR" ~/.local/bin/cj doctor
```

That form applies only to bbin's launcher. With any of these launchers, only
`cj doctor`, `cj skills`, `cj run` with no arguments and `cj doc` work inside
the sandbox; recipes that start provider turns, call `gh`, or use the network
have to run outside it.

| Command | Does |
|---|---|
| `cj skills [--all] [NAME]` | List skills as EDN, or print one skill's SKILL.md |
| `cj run [--all] [-q EXPR]` | List recipes; `--all` includes shadowed ones and paths |
| `cj run NAME ARGS...` | Run a recipe and print its result as EDN, without `:usage`, `:settings-sources`, `:instructions` and `:native` unless `--raw`; `-q EXPR` prints EXPR of the result instead (see `cj edn`); `--help` prints its docs; `--durable` journals the run so `cj resume` can continue it; `--receipts` writes lifecycle receipts for its provider turns on stderr and to a file per run |
| `cj runs [--all]` | Durable runs started in this directory (`--all` for every one) as EDN: id, recipe, status, start and update times, pending gates |
| `cj resume ID [--receipts] [--raw] [-q EXPR]` | Run a durable run again with the arguments it started with; completed steps return their stored values, and a completed run prints its stored result, as `cj run` prints one |
| `cj respond ID GATE CHOICE` | Answer a durable run's pending gate, from any directory |
| `cj dash [--port N] [--project DIR]... [--workspace]` | Serve a read-only page on 127.0.0.1 of what each project has in flight, updated live: durable runs, receipt turns, worktrees with claims, open pull requests with checks and review state, and recent sessions; prints its URL as EDN. [cj dash](#cj-dash) |
| `cj watch [--every 60s] [--once] [--project DIR]... [--stall 20m] [--restart-stalled] [--notify CMD] [--install]` | Resume this project's interrupted durable runs, report runs that look stalled and gates waiting for an answer, one EDN line per event, with no model calls; `--install` writes a login agent that runs it. [cj watch](#cj-watch) |
| `cj doc NAME` | Print a recipe's docs, or a library namespace's or var's (`cj doc clajent.gh/pr-view`) |
| `cj promote NAME [--to user\|built-in] [--dry-run]` | Copy a recipe one layer up, with the `project.*` code it needs renamed to `user.*`; never deletes the source |
| `cj copy NAME [--to project\|user] [--as NEW] [--dry-run]` | Copy a built-in or user recipe into `.cj/recipes/` (or `~/.config/cj/recipes/`) to edit, renaming its ns; never overwrites |
| `cj agent [OPTIONS] PROMPT...` | Run one Claude or Codex turn without a recipe or code and print `:status`, `:text`, `:data`, `:error`, `:session`, `:usage`, `:cost-usd` and `:budget` as EDN. The prompt is the words, `-` for stdin, or a request map in the library's shape (`'{:prompt "..."}'`, or `--request FILE`, `-` for stdin) with flags merged over it. The turn runs as a recipe turn does: the `:default` tier (`--tier`, `--provider`, `--model`), hermetic, with the project's instructions and `--budget-usd`. Read-only unless `--write`, which claims the git checkout for the turn; `--tools none` runs as a direct API call on a tier with `:engine :api`; `--worktree NAME` runs it with `--write` on a new branch in its own worktree and adds `:worktree` and `:diff-stat`, committing nothing. `--schema FILE`, `--tools`, `--hooks`, `--resume ID`, `--timeout-s`, `--cwd`; `--text` prints only the text, `--raw` the full result, `--dry-run` the plan with the provider argv. Exits 1 when the turn did not complete; `cj agent --help` lists the options |
| `cj eval 'FORMS'` | Evaluate Clojure with `git`, `gh`, `agent`, `run`, `task`, `work`, `proc` aliased and `cwd` bound to the directory `cj` was run from |
| `cj edn EXPR [FILE] [--json\|--lines\|--table]` | Read one EDN value from FILE or stdin, evaluate EXPR with it bound to `%` and `cj eval`'s aliases, and print the result as EDN, JSON, one item per line, or a seq of maps as aligned columns. [Smaller output](#smaller-output) |
| `cj nrepl [--port N] [--jvm]` | Serve nREPL on 127.0.0.1 in the foreground, with the same aliases and `cwd` in `cj.user`; writes `.nrepl-port` and prints the port as EDN |
| `cj recall list\|show\|transcript\|search\|current\|index` | Past Claude and Codex sessions for this project (`--all` for every project) as EDN, with `:complete?` and `:diagnostic-counts`; from a SQLite index when pod-sqlite is found, else a bounded scan (`:engine`). [RECALL.md](docs/RECALL.md#cj-recall) |
| `cj worktree list\|new\|path\|rm\|prune` | The repository's git worktrees as EDN: `list` with claims, dirty state and pull requests; `new NAME [--base REF]` under `../REPO.worktrees`; `path NAME` prints the path alone, for `cd "$(cj worktree path NAME)"`; `rm NAME [--force] [--delete-branch]`; `prune --merged [--dry-run]` removes clean, unclaimed worktrees whose pull requests merged, squash merges included, with their branches, but not the one it runs from |
| `cj config [--origin] [-q EXPR]` | Print the merged `cj.edn` config; `--origin` adds the layer of each value |
| `cj config init [--dry-run] [--no-house-rules]` | Write `~/.config/cj/cj.edn` with a `:default` tier for an installed CLI, seeded with the model and effort from its own config, and `~/.claude/CLAUDE.md` named as house rules for hermetic turns; never overwrites |
| `cj doctor [-q EXPR]` | Check tools on PATH, provider sign-in, plugin state, config layers, the source roots, and whether the repository has a check recipe; list the capabilities each recipe declares for its turns |
| `cj project init [--dry-run] [--check] [--dir DIR]` | Write the `.cj/recipes/check.clj`, `.cj/cj.edn` and `AGENTS.md` a repository lacks, on a new branch in a worktree with a draft pull request, and with `--check` run the check once; prints the plan as EDN first; never overwrites |
| `cj hook` | Handle one Claude Code or Codex hook event: JSON on stdin, JSON on stdout, always exit 0; `--turn NAME` runs one handler a recipe attached to its turn |
| `cj init [--dry-run] [--host claude\|codex]` | Copy `plugin/` to `~/.local/share/cj` and install it through each host's plugin CLI |

`cj doctor` runs `claude auth status` and `codex login status` for the CLIs on
PATH and reports each under `:auth` as `{:signed-in? ...}`. Exit 0 is `true`;
another exit is `false`, with `:exit`, and adds a `:provider-not-signed-in`
entry under `:warnings` with the command that signs in. A status command that
cannot start or does not exit within 10 seconds is `:unknown`, with `:error`,
and adds a `:provider-sign-in-unknown` warning.

`cj project init` sets up a repository for cj. It reads the files of the remote
default branch's commit (`origin/HEAD`, else `origin/main` or `origin/master`,
else HEAD), not the checkout, prints its plan as EDN, then writes each of these
that the commit does not have (a symbolic link or submodule at the path or a
directory above it counts as having it):

- `.cj/recipes/check.clj`, a check recipe over `clajent.checks`. Its commands
  come from the `run:` steps of the `.github/workflows/*.yml` workflows that
  run when a pull request opens or updates, or on a push that is not only of
  tags. Each line of a step that is a check command on an allowlist (cargo
  fmt `--check`, clippy, build and test, npm-style `test` and `lint` scripts,
  pytest, ruff, go vet and test, make `check` or `test`, clojure and lein
  tests, including `-m cognitect.test-runner` or `kaocha.runner` and
  `bin/kaocha` beside a `tests.edn`, a `bb` task named `test`, `lint` or
  `check` or ending in `-test`, `-lint` or `-check` that `bb.edn` defines,
  and the like, never with a flag
  that writes files or installs packages, such as `--fix`, `--write` or
  `--install-types`, and never a `package.json` script that passes one)
  becomes a step of its own, with the
  workflow, job and step `env:` and the working directory, including
  `defaults.run` and `cd` lines. Steps in a job with an `environment:`, steps
  or jobs with an `if:` or `continue-on-error`, steps that use `${{ }}` in
  `run`, `env` or `working-directory`, or a shell other than bash or sh
  (including a Windows runner's default), the lines inside and after a
  multi-line `if`, loop or heredoc, and every other line, such as installs and
  deploys, are left out and listed under `:skipped-steps` with a reason. For
  a `bb` task, only the literal calls in `bb.edn` are checked: in the task,
  the tasks it `:depends` on or runs with `run` or a nested `bb`, and the
  `:init`, `:enter` and `:leave` hooks, each `shell`, `process` or `clojure`
  call must have string arguments that form a check command, under the same
  `package.json` rule, and no call may name a function on a best-effort list
  of ones that write files, such as `spit` or `fs/delete-tree`. A task that
  writes files is `:writes-files`; one that runs another command, a computed
  one, one a threading macro such as `->>` adds arguments to, or an
  `:exec-fn` is `:not-a-gate`, and so is a step whose env sets
  `BABASHKA_EDN`. Code the task loads through `:requires`,
  `requiring-resolve`, `load-file` or Java interop is not analyzed, so a task
  that passes can still do anything. This filters for sensible gates and is
  no safety boundary, which is why the check runs only with `--check`.
  Without such lines the commands come from the toolchain: Cargo (`fmt
  --check`, `clippy -D warnings`, `build`, `test`, with `--workspace` for a
  workspace), `bb.edn`'s `test` task by the same rule and
  `deps.edn`'s `:test` alias when it has `:main-opts` or `:exec-fn`,
  `package.json`'s `lint` and `test` scripts that write no files,
  `ruff` and `pytest` when `pyproject.toml` configures them (through `uv run`
  or `poetry run` when there is a lockfile), `go vet` and `go test`, and, when
  none of those is found, a Makefile `check` or `test` target. Em dash and
  commit message steps follow. When the commit has a check recipe already
  (`:detected :check-recipe? true`: the file, or a symbolic link at its path
  or to a directory that has it), the plan says `:gates-unused
  :check-exists`, and `AGENTS.md` and the pull request point to that recipe
  instead of listing the commands.
- `.cj/cj.edn`, with the README, CHANGELOG and test-list files it finds as
  `plan-issues` `:merge-friendly` files, and `:stop {:recipe check :when
  :dirty}` commented out: with it, a failing check blocks every agent stop
  that left changes, so turn it on once `cj run check` passes.
- `AGENTS.md`, with the layout, the check command and the conventions the
  check enforces. Personal rules belong in house rules (`:context
  :house-rules`), not in the repository.

With `--dry-run` it stops after the plan. Otherwise it needs an `origin`
remote. It makes the branch `cj-project-init` from that commit in a worktree
under `../REPO.worktrees`, commits the files there, pushes the branch to
`origin`, opens a draft pull request against the default branch, and prints
the result as a second EDN value. It does not run the gates it found, since
they are not reviewed yet: `:check` is `{:ran? false :hint ...}`. With
`--check` it runs `cj run check` in the worktree once and puts the check's
`:ok?`, `:failed` and `:skipped` under `:check`. The worktree has no
installed dependencies, so a failing `:check` has a `:note` saying a step may
pass in a checkout that has them. A failure after the
worktree exists lists the commands that remove it and the branch under
`:cleanup`. The checkout it runs from is not changed. `--dir DIR` names the
repository when it is not the current directory. `cj doctor` reports `:project`
in a repository and suggests `cj project init` when the current directory has
no `.cj/recipes/check.clj`.

A skill is guidance for an agent: `skills/NAME/SKILL.md` with frontmatter `name`
and `description`. A recipe is something to run: `recipes/NAME.clj`, one file
whose `ns` docstring documents it and whose `:cj/args` metadata declares typed
arguments that cj parses before calling `-main`. Each layer root holds `skills/`
and `recipes/`: this repository (built-in), `~/.config/cj` (user), and `.cj/` in
the current directory (project). For skills and recipes separately, project
beats user beats built-in. `cj run --all` and `cj skills --all` list every
layer's entries with their paths and what shadows them.

A recipe signals failure through `:status` or `:ok?` in the map it returns.
`cj run` prints the result and exits 1 when `:status` is `:failed`,
`:cancelled` or `:timed-out`, or `:ok?` is false, with
`cj: recipe reported ...` on stderr. Other results, including nil and non-map
values, exit 0. A thrown exception also exits 1 and prints its message. A
recipe that printed its own output (`extract --csv`) returns its result with
`:cj/printed true` in the metadata: `cj run`, `cj eval` and `cj resume` of a
completed durable run do not print it, and for `cj run` and `cj resume` its
`:status` or `:ok?` still sets the exit status. `run-recipe` in nREPL returns
it like any other result, so the REPL shows it after the recipe's output.

### Smaller output

`cj run` and `cj resume` leave `:usage`, `:settings-sources`, `:instructions`
and `:native` out of every map in a recipe's result; `--raw` prints them.
`:status`, `:error`, `:cost-usd`, `:budget` and the recipe's own fields stay.
The check recipe prints a summary unless `--verbose`, and `address-review`
names each finding by number, file and line unless `--full`.

`cj edn EXPR [FILE]` reads one EDN value from FILE, or stdin, evaluates EXPR
in `cj.user` with the value bound to `%`, and prints the result. EXPR has
`cj eval`'s aliases and `cwd`, and may be several forms; the last one's value
prints. `--json` prints it as one line of JSON (keywords as their names),
`--lines` prints each item of a collection on its own line (a string as it
is), and `--table` prints a map or a seq of maps as columns. An EXPR that does
not read or compile, or that throws on the value, fails with `:kind
:invalid-input`. `-q EXPR` on `cj run`, `cj resume`, `cj doctor` and
`cj config` applies EXPR the same way before printing, so no pipe is needed;
`cj run` compiles it before the recipe starts, and when it throws on the
result, prints the whole result after the error and exits 1.

```sh
cj run review-pr 42 | cj edn '(map #(get % "summary") (get-in % [:review "findings"]))'
cj run check -q '(select-keys % [:ok? :failed])'
cj doctor -q '(:warnings %)'
cj edn '(get-in % [:review "findings"])' review.edn --table
```

`cj run NAME --receipts ARGS...` (or `cj resume ID --receipts`) writes a
receipt on stderr as each provider turn the recipe runs through
`clajent.cli.hooks/run!` (every built-in recipe's turns) starts, reports its
native session, runs (every minute) and finishes; stdout keeps the one EDN
result. Each receipt is one line, `cj: receipt ` and an EDN map, so it can be
told apart from cj's other stderr lines (`clajent.cli.receipts/parse` reads
them). Each has `:cj/receipt` (`:start`, `:session`, `:status` or `:finish`),
`:at`, `:recipe`, `:run` (the durable run id), `:turn-id` (the attempt's
`:turn-id` in a `work-issue` result) and `:owner`, `{:pid :started}` of the cj
process running the turn, as a worktree claim records it. `:start` adds
`:cwd`, `:provider`, `:model`, `:envelope` and, for the turns of
`work-issue`, `work-issues`, `address-review` and `fix-ci`, `:tier`; `:finish` adds
`:status`, `:session` and the error's `:kind`. A turn without `:finish` is
running only while `:owner` is live. Receipts hold no prompts, model output or
error messages. `cj doc clajent.cli.receipts` describes each one.

The same receipts are appended, one EDN map per line, to the run's file under
`$XDG_STATE_HOME/cj/receipts` (default `~/.local/state/cj/receipts`):
`ID.edn` for a durable run, else `RECIPE-STARTED-PID.edn` for the cj process.
A watcher that does not own the run's stderr reads them with
`clajent.cli.receipts/scan`, which gives each turn's latest state, `:running`,
`:finished` or `:abandoned` (no `:finish` and its owner is gone).
`:receipts {:file true}` in `cj.edn` turns receipts on for every `cj run` and
`cj resume` without `--receipts`, and `:receipts {:stderr false}` keeps them
in the file only. When a run with receipts on starts, files last written more
than `:receipts {:keep-days N}` days ago (default 7) are deleted, unless a turn
in one is still running. A `:receipts` with another key, or with a value
other than true or false for `:file` and `:stderr` or a positive whole number
for `:keep-days`, fails `cj run` and `cj resume` before the recipe starts,
and `cj doctor` lists it under `:config :problems`.

Recipes that write do not switch the checkout they run from (unless
`work-issue --here` asks for it): `work-issue`, `work-issues`,
`address-review` and `fix-ci` run in a worktree of their branch, making one when none has
it, and claim it while the turn runs (`git worktree lock` with the cj process's
pid and start time). A recipe whose worktree a live process has claimed stops with
`:kind :worktree-claimed` and names the owner; a claim left by a process that
has exited is taken over. Start work by hand with `cj worktree new NAME` and
clean up with `cj worktree prune --merged`.

Built-ins:

- skills: `cj` (commands, layers, conventions), `run` (writing recipes),
  `examples` (example recipes for common patterns)
- `address-review` (recipe): `cj run address-review NUMBER --review FILE [--findings high,medium,low] [--skip-finding N] [--skip TEXT] [--allow-stale-review] [--full]` runs one `work-issue`-style turn in the worktree of the PR's branch (made from the local or remote branch when there is none) that fixes or declines each finding of a review packet and reports `:addressed` per finding, by its number, file and line with `:status` and `:note`, and the turn's own `:summary`; `--full` adds each finding's text and the provider's final message (`:text`). The packet is a saved `review-pr` result or another review's findings in the same shape, `{:review {"findings" [{"severity" "high" "file" "src/a.clj" "line" 10 "summary" "..."}]}}`, with optional `:version`, `:repo`, `:pr`, `:head` (the reviewed commit), `:review-source`, `:reviewers` and `:provider` (the provider that made a `review-pr` result); a packet for another repository or PR is refused, one whose `:head` is not the PR's head commit stops with `:kind :stale-review` unless `--allow-stale-review` is given, one with no `:head` runs with a warning, and the result keeps the metadata under `:review-packet` with `:head-status` (`:current`, `:stale` or `:unknown`). Findings are numbered by their place in the packet; `--skip-finding` leaves out a finding by that number and `--skip` those whose file contains TEXT, and the result lists them under `:findings :skipped`; commits, pushes and posts nothing
- `ask` (recipe): `cj run ask QUESTION... [--dir DIR]` runs one read-only turn in a directory and prints the answer with sources (path, line, quote) and a confidence as EDN; changes nothing. It is the short template to `cj copy` for a first recipe
- `extract` (recipe): `cj run extract FILE... --schema FILE [--csv] [--concurrency N]` pulls fields out of text files with a JSON Schema object the caller supplies (JSON, or EDN with keywords read as strings), made strict for Codex (`additionalProperties` false, every property required, a property the schema did not require nullable). A schema with `$ref`, `oneOf`, `allOf`, `not`, a free-form object, or a value keyword such as `format`, `pattern` or `minLength` whose value is the wrong kind is `:invalid-input` before any turn; other keywords pass through unchecked. It runs one structured turn per file through `task/map!`, with the file's text in the prompt marked as data; Claude gets no tools and no MCP servers, and Codex gets the read-only sandbox with its shell, connectors, sub-agents, image viewing and web search off, and keeps its other built-in tools. A file over 200,000 bytes gets `:status :too-large`, and one that is not UTF-8 text `:status :not-text`, with no turn; after a turn stops at a provider usage limit the remaining files are `:not-started`. A work contract checks each turn's data against the strict schema: `:accepted` with `:data`, or `:rejected` with `:problems`. Prints `{:results [{:file :status :data ...}] ...}` as EDN, or with `--csv` one row per file and one column per top-level property, with the warnings on stderr; changes nothing
- `fix-ci` (recipe): `cj run fix-ci NUMBER [--check NAME] [--repo OWNER/REPO]` reads the PR's checks with `gh pr checks` and, for each failing one (gh's fail bucket; `--check` keeps only those with that exact name), the end of its failed steps' log with `gh run view --job ID --log-failed`, up to 20,000 bytes from a whole line, or an equal share of 120,000 bytes when more than six checks are read. It then runs one `work-issue`-style turn in the worktree of the PR's branch, as `address-review` does, that is asked for the smallest fix and a run of the project's checks; when the PR's head changes after its checks are read, it stops with `:kind :stale-checks` before any log or turn. Prints `:checks` (name, workflow, conclusion, link and `:log-bytes` kept, or `:log-error` when there was no log to read), `:ci`, `:summary`, `:changes` and `:diff-stat` as EDN. When no check is failing it runs no turn and returns `:status :nothing-to-do` with a `:reason`; commits, pushes and reruns nothing
- `plan-issue` (recipe): `cj run plan-issue NUMBER [--markdown]` runs one read-only turn over an issue and the code it touches and prints an implementation plan (summary, files, steps, tests, risks, open questions) as EDN, or as a pull request body with `--markdown`; changes nothing
- `plan-issues` (recipe): `cj run plan-issues NUMBER... [--label NAME] [--concurrency N]` plans issues using the `:fast` tier (`--tier` overrides), reports per-plan and total costs, and orders work into concurrent waves. Shared-file edges list `:files`, `:merge-friendly` and `:conflicting`; only conflicting paths separate waves. Configure `:recipes {plan-issues {:merge-friendly [...]}}` in user or project `cj.edn` (project vectors replace user vectors; default `["CHANGELOG.md"]`). Literals match exactly or by path suffix; Java NIO globs match repository-relative paths (`*` within a directory, `**` across directories). `cj run plan-issues --from PLAN.edn [--concurrency N]` recomputes waves without new turns or GitHub calls, retaining historical costs and saved dependency, semantic and open-PR information. Legacy results warn about missing overlap information. Prints `{:waves :edges :plans ...}` as EDN; changes nothing
- `prepare-issue` (recipe): `cj run prepare-issue NUMBER [--plan FILE]` makes a worktree and branch with an empty kickoff commit, pushes it, and opens a draft pull request whose body is the issue's plan, from a saved `plan-issues` or `plan-issue` result or a new planning turn; runs no implementation turn
- `recall` (recipe): `cj run recall QUERY... [--all] [--archive claude|codex] [--limit N] [--brief SCOPE]` searches this project's past Claude and Codex sessions as `cj recall search` does (`--all` for every project), leaving out the sessions cj runs inside, and reads a transcript window around each of the first `--limit` hits (default 10) of the 5 best sessions, taking each session's first hit before any second one (sessions ranked by best hit on the index, and by hit count and then newest hit on the scan); `cj run recall --recent N` reads the end of the N most recent sessions instead. Reading stops once the excerpts fill the prompt's budget. It then runs one turn over those excerpts. Claude gets no tools and no MCP servers, even with `--ambient`. Codex has no switch for all of its tools, so it gets the read-only sandbox with never approval, its shell, connectors, sub-agents, image viewing and web search turned off, and keeps its other built-in tools, such as `apply_patch`, which the sandbox refuses. Neither provider saves the turn's session. Prints a summary with `decisions`, `open_threads` and `findings`, each with `{session, line}` sources (a source naming a line the excerpts do not show is dropped and listed under `:dropped-sources`), and the reads' `:complete?` and `:diagnostic-counts` as EDN. When nothing is found it runs no turn, and says when the archive was not fully searched. `--brief SCOPE` also saves the summary as a `clajent.context` brief one version above the highest saved, under `$XDG_STATE_HOME/cj/context` (default `~/.local/state/cj/context`), and the run exits 1 when the brief is not saved; otherwise changes nothing
- `research` (recipe): `cj run research QUESTION... [--source TEXT]... [--quick] [--concurrency N] [--max-sources N] [--no-verify] [--markdown]` researches the question in branches, one per `--source` (a URL, a site or a named source; at most 10), or without `--source` one per sub-question that a planning turn without web tools proposes (1 to 5, one for a narrow question). Each branch is a turn with web search and fetch only, no file tools and no project instructions, in a new empty temporary directory (Claude: WebSearch and WebFetch, no MCP servers; Codex: live web search with its shell, apps, multi_agent and view_image features disabled and the read-only sandbox), run concurrently through `task/map!` with a shared `--budget-usd`; a work contract checks each branch's findings (claims with url, title and quote), gaps and caveats, and a failed branch, or one with no findings, does not stop the others. Unless `--no-verify`, the recipe then fetches each cited page itself, with no model call, through `clajent.http/request` (https and public addresses only, redirects rechecked, 10 seconds, 2 MiB, 3 redirects), and looks for each quote in the page's text after normalizing whitespace, case, quote marks and dashes and removing quote marks around the quote: each source gets `"verified"`, `true`, `false` (fetched, not found in its HTML) or why it could not be checked (`:unreachable`, `:not-text`, `:too-large`, `:refused`, `:no-quote`, or `:skipped` for pages past the first `--max-sources` a branch cites with a quote), replacing any a turn gave, the synthesis turn is told which, the answer's sources keep the flag, `:quotes` counts them, and the result warns when a quote was not found; under `--durable` each branch's check is part of its step, so `cj resume` does not fetch its pages again; `--quick` checks its sources the same way, and with `--no-verify` no source keeps a `"verified"` a turn gave. With two or more branches with findings, one synthesis turn without web tools compares their output (not page text) into the answer, agreements, conflicts with each side's sources, sources (only pages a branch cited, once each), caveats and a confidence; the budget sets aside an equal share for it before the branches start. A branch turn can spend that share too once fewer than two branches can have findings, and once the branches' part is spent, a branch starts on that share unless two other branches have findings or are still running. One branch with findings is its own answer, and when the synthesis turn cannot run, the answer joins the branches' findings with a warning. The planning and synthesis turns get no tools with Claude; with Codex they keep its other built-in tools under the read-only sandbox. `--quick` runs the question as one web turn instead, with no planning, branches or synthesis. A run is 1 turn with `--quick` or one `--source`, N+1 for N sources, 2 for a narrow planned question and N+2 for N planned sub-questions. Under `--durable` the plan, each branch and the synthesis are steps, so `cj resume` does not redo finished turns. Prints the answer, the plan, each branch, the tool calls it observed and warnings as EDN, or the answer as markdown with `--markdown` (warnings to stderr); changes nothing
- `review-pr` (recipe): `cj run review-pr NUMBER` runs one read-only review turn and prints findings as EDN, with the PR's `:repo` and the `:head` commit it reviewed, a review packet that `address-review` reads; posts nothing
- `ship` (recipe): `cj run ship WORKTREE... [--issues N,...] [--merge] [--findings high,medium,low] [--result FILE] [--durable]` takes worktrees that `work-issue` or `work-issues` left to reviewed pull requests, one branch at a time, stopping a branch at its first failure: it commits the changes with a conventional message from the issue's title, merges `origin/main`, runs the project's check recipe, pushes, finds the branch's open pull request into the base from the remote's repository (such as the draft `prepare-issue` opened) or opens a draft one whose body comes from the work result, waits until GitHub reports the pushed head, runs `review-pr` and `address-review` on the selected findings, commits and checks again, appends a Result section (findings and what was done, check counts, cost) and marks it ready. With several branches it checks a temporary branch that merges all of them onto main and says in each pull request whether they merge in any order; a batch that conflicts or fails the check fails those branches and keeps their pull requests drafts, and is not journaled, so `cj resume` runs it again, after checking and pushing any fix committed in a branch's worktree since, on each branch's current commit. `--merge` merges each pull request only when its worktree has no uncommitted changes, its branch includes current main, the last check passed on its head, every selected finding is fixed or declined with a reason, the batch passed on the branch's commit, no choice for a person is open, and no GitHub check of the pull request fails or is pending (it reads them up to 60 times 10 seconds apart while one is pending; a pull request with no checks passes), by squash unless `:recipes ship {:merge-method :merge}` says otherwise, then, once GitHub reports it merged, removes its worktree and branch and reports whether `plugin/` changed. A declined finding or a list of choices in the turn's summary holds that pull request as a draft, and makes one an earlier run marked ready a draft again; with `--merge --durable` it opens a gate, `:pr-NUMBER`, that `cj respond` answers, while the other branches go on. It refuses a worktree on the base branch or the remote's default branch. The Result section sits between `<!-- cj ship: result -->` and `<!-- /cj ship: result -->`, and a rerun replaces only that part of the body. Under `--durable` each step is journaled, and a run in which a branch failed ends `:failed` with the result so far under `:result`, so after committing the fix in its worktree, `cj resume ID` runs the failed steps again, and continues an address turn that stopped at a usage limit on the edits it left
- `summarize` (recipe): `cj run summarize PATH [--glob PATTERN] [--concurrency N] [--markdown]` summarizes a file or a folder into a brief. The recipe reads each file and puts its text in the prompt, skipping symbolic links and files that are empty, unreadable, not UTF-8 text, over 100,000 bytes, past the first 100, or over 1,000,000 bytes in total, and lists them under `:skipped`. For a folder it runs one read-only turn per file (`summary`, `key_points`, `decisions`, `open_questions`), `--concurrency` at a time, then one merge turn over those results; for a single file, one turn. At a provider usage limit it starts no further turn and makes no brief; with `--durable`, `cj resume` continues it. Prints the brief, with the files each point came from, as EDN, or as markdown with `--markdown`; changes nothing
- `triage` (recipe): `cj run triage [--repo OWNER/REPO] [--label NAME] [--limit N] [--unlabeled]` reads open issues and the repository's labels with gh and runs one read-only structured turn per batch of issues using the `:fast` tier (`--tier` overrides). A batch holds at most 20 issues and 40,000 characters of issue text; each prompt also carries the label list and, with more than one batch, the number and title of every issue read. Prints, per issue, `kind`, `area`, `priority`, `size`, `labels` (only labels the repository has; others are listed under `:dropped`), `duplicate_of` and `reason`, plus the `gh issue edit` commands that would add the labels, as EDN; changes nothing
- `work-issue` (recipe): `cj run work-issue NUMBER` runs one implementation turn on a new branch in a new worktree under `../REPO.worktrees`, leaving the current checkout on its branch; `--worktree PATH` or `--branch NAME --existing` runs on a prepared branch, keeping its kickoff commit, and `--here` switches the current checkout instead; commits nothing
- `work-issues` (recipe): `cj run work-issues NUMBER... [--concurrency N]` runs the `work-issue` turn for each issue concurrently, each in a new git worktree and branch under `../REPO.worktrees`; reports each issue's result, the summed cost and paths changed by more than one issue; commits, pushes and removes nothing. `--plan FILE`, a saved `plan-issues` result, runs the plan's next wave not yet done, including issues `prepare-issue` prepared, on their branches, adds each issue's plan as `:pr-body` and reports how well the predicted files matched the changed ones under `:calibration`

Shared library code goes in two source roots that `cj run`, `cj eval`,
`cj doc` and `cj nrepl` add to the classpath when they exist: `~/.config/cj/src` holds `user.*`
namespaces (files under `src/user/`) and `.cj/src` holds `project.*` namespaces
(files under `src/project/`). A recipe can then
`(:require [project.gh-helpers :as h] [user.prompts :as p])`. Project code that
requires `user.*` will not run on another machine; `cj doctor` lists it under
`:warnings`, with files outside their root's prefix directory.

Use `cj run` and `cj eval` unless something has to stay alive between
commands: each call is a new process. `cj nrepl` keeps one process alive for a
REPL client such as [clojure-mcp](https://github.com/bhauman/clojure-mcp) or an
editor, so an agent can start a workflow with `run/start!` and come back to it
in later calls (`run/snapshot`, `run/events`, `run/respond!` on a gate), keep
results in vars, or develop a recipe and run it again after each edit. It
listens on 127.0.0.1 only, picks a free port unless `--port N` is given, writes
`.nrepl-port` in the current directory, prints the port as EDN, and runs until
it is interrupted. Clients evaluate in `cj.user` after `(in-ns 'cj.user)`,
which has `cj eval`'s aliases, `cwd`, and `clajent.cli.api`'s
`(run-recipe "review-pr" {:pr 42})`, `(recipe-doc "review-pr")`, `(recipes)`
and `(skills)`. `run-recipe` goes through the same lookup, argument checks and
errors, tier and `:user-settings` rules as `cj run` and returns the result.
`cj nrepl --jvm` runs the server on the JVM through `clojure` and the `:nrepl`
alias in `deps.edn`: it pays the JVM's startup once, then has full Clojure. On
the JVM the library runs, but built-in recipes may not, since they target
Babashka. A REPL holds state only while the process lives; `clajent.durable`
runs are what survive a restart. [Chapter 9](docs/tutorial/09_persistent_repl.clj)
of the tutorial drives a workflow with a gate this way.

REPL evaluation is unrestricted code execution with the user's permissions,
outside the hooks and permission prompts that guard an agent's Bash and edit
tools. Recipe turns do not load the user's MCP servers (see below), so a
clojure-mcp in the user's own setup is not available to them; a recipe that
gives its turn a REPL must treat that as write access.

Each layer may also hold a `cj.edn`: `cj.edn` in this repository (built-in),
`~/.config/cj/cj.edn` (user) and `.cj/cj.edn` (project). They merge in that
order; maps merge deeply and other values replace. Its `:tiers` name request
fragments, so recipes ask for a tier rather than a provider or model:

```clojure
{:tiers {:default {:provider :claude}
         :strong {:provider :codex :model "MODEL"}}
 :recipes {review-pr {:tier :strong}}}
```

A tier has `:provider` (`:claude`, `:codex`, or `:auto` for the first of those
on PATH; a tier without one takes `:default`'s), an optional `:model`, and
optional `:provider-options` limited to model tuning (`:effort`,
`:max-thinking-tokens`, `:fallback-model` for Claude; `:reasoning-effort`,
`:reasoning-summary`, `:verbosity` for Codex). Tiers cannot change tools,
permissions, sandboxing, settings, or MCP servers; recipes set those through
the capabilities they declare (see below). An
unconfigured `:fast`, `:default`, or `:strong` falls back to `:default`, and
`--tier` with any other unconfigured name is an error; the built-in file sets only
`:default {:provider :auto}` and names no models. For a run, `--tier`,
`--provider` and `--model` win, then `:recipes NAME :tier`, then the tier the
recipe declares as `:cj/tier`, then `:default`. Recipes call
`(clajent.cli.config/tier name overrides)` for a fragment to merge into an
`agent/run!` request.

A tier may name a `:fallback` tier:

```clojure
{:tiers {:default {:provider :codex :model "MODEL" :fallback :claude-default}
         :claude-default {:provider :claude}}}
```

When a `work-issue` or `work-issues` turn fails with error kind `:capacity` (see
[API.md](docs/API.md)) and HEAD and `git status` are as they were when it
started, the recipe runs the turn once more on the fallback tier. A turn that
changed the checkout is never retried, and `--provider` or `--model` turns the
fallback off. Results report every turn in `:attempts`
(`[{:tier :provider :model :status :session :turn-id :error}]`, with each
error's `:kind` and `:message`, the turn's native `:session`, nil when the
provider reported none, and `:model`, nil for the provider's default), the tier
that finally ran in `:tier`, its `:session`, the cost of all turns in
`:cost-usd`, and in `:envelope` the cj source revision (`:cj`) and provider CLI
versions (`:providers`) the turns ran with.
A fallback that cannot be used (it names no configured tier, or its provider is
not on PATH) does not stop the run: the recipe goes ahead without one and reports
it under `:warnings`. `cj config` prints a warning on stderr, and `cj doctor`
lists `:problems` under `:config`, for a fallback that names no configured tier
or names its own tier. Longer cycles are fine, since a recipe takes one hop.

A turn that stops at a provider usage limit (error kind `:usage-limit`, see
[API.md](docs/API.md)) is not retried on the fallback. Its result has
`:status :interrupted`, not `:completed` or `:failed`, and cj exits 1. A
warning says whether the worktree holds partial, unchecked edits, and
`:session` names the turn's native session; commit or discard the edits
before running the recipe again, since a dirty worktree is refused.
`address-review` reports its findings as `:not-attempted`.
`work-issues` and `plan-issues` then start no further turn, and their result
has `:status :interrupted` and `:stopped`: what finished, what was interrupted
or not started, the limit's `:resets-at` when the provider gave one, and
`:continue`, `cj resume ID` in a durable run, which reruns the interrupted
turns and counts what they spent against `--budget-usd`. With
`--wait-for-reset` they wait until 30 seconds after the reset instead, when
that is at most 6 hours away, and then continue. Either way an interrupted
`work-issues` turn continues its native session, told that its previous turn
was interrupted, in its worktree as it was left. A resume that finds the
budget spent fails the interrupted item with error kind `:budget` and ends;
a `work-issues` issue keeps the stopped turn's `:session`, warning,
`:changes` and `:diff-stat`. Codex gives its reset time only as text, so a
Codex limit always stops the run.

The plugin carries one skill that points agents at `cj skills` and `cj run`, so
new entries appear without reinstalling it. Re-run `cj init` after updating clajent.

The plugin also registers `cj hook` (through `bin/cj-hook`, which finds `cj` in
`CJ_BIN`, `~/.local/bin/cj`, then PATH) for three events. At `SessionStart` and
`SubagentStart` it adds a brief of at most 1,500 characters: that `cj` is
available, the project and user recipes and skills, and `cj doctor` warnings. It
is silent outside a project when there are no warnings. At `Stop` it runs a check
recipe when the project's `.cj/cj.edn` asks for one:

```clojure
{:stop {:recipe check :args ["--skip-jvm"] :when :dirty}}
```

The recipe runs in process unless `stop_hook_active` is set, and with
`:when :dirty` only when `git status --porcelain` prints something. A result with
`:ok? false` blocks the stop with its `:failed` steps and an excerpt of each; any
other result or error is reported as a message and does not block. Output the
recipe prints goes to stderr, so it cannot corrupt the hook's JSON. The gate reads
only the project's `.cj/cj.edn`. After a passing run, the gate records a
fingerprint of the tested tree (HEAD, the diff of tracked files, the paths and
contents of untracked files that are not ignored, the gate command, and the gate
recipe's source wherever it lives) in the plugin data directory
(`CLAUDE_PLUGIN_DATA`, or `PLUGIN_DATA` on Codex), one record per repository and
working directory, and skips the recipe while the fingerprint matches. A failed
run clears the record, and if fingerprinting fails the gate simply runs. The plugin is installed once per user, so its
Stop hook timeout is one value for every project: 600 seconds unless
`cj init --stop-timeout-s N` sets another. A gate recipe that runs longer is cut
off by the host and does not block. More handlers go in
`:hooks`, keyed by kebab-case event, for example
`{:hooks {:stop [project.hooks/my-check]}}`; a handler takes the event map
(kebab-case keys) and returns nil or a map of `:context`, `:block`, `:message`
`:continue`, or `:deny` (`PreToolUse` only). Codex runs plugin hooks only after they are approved in `/hooks`.
Codex trusts hooks by hash, so `cj init` writes `hooks.json` only when its
content changes and reports `:hooks-changed?`; when it is true, Codex asks for
approval again.

Recipes can also attach hooks to the provider turn they drive, without the
plugin: `clajent.cli.hooks/run!` adds `cj hook --turn NAME` hooks to a Claude
request's `--settings`, turns on `:include-hook-events`, and reports what fired.
Recipe turns are hermetic: they get no ambient context from the machine (user
and project settings, `CLAUDE.md` and `AGENTS.md` discovery, auto-memory, user
skills, Codex config, the environment beyond an allowlist), only the house
rules and project instruction files they are given explicitly. `:context` in
your user `~/.config/cj/cj.edn` names the house rules
(`{:context {:house-rules ["~/.claude/CLAUDE.md"]}}`); a project's
`.cj/cj.edn` cannot set it. `--ambient`, or `:context {:mode :ambient}`, runs a
turn as before: Claude with `--setting-sources project,local` and Codex with
`--ignore-user-config`. `--user-settings`, or `:recipes NAME {:user-settings
true}` in your user `cj.edn`, loads your provider settings within either mode
(a project's `.cj/cj.edn` cannot); results report `:context`, `:user-settings`
and, for ambient Claude turns, `:settings-sources` (see
[CONTEXT-HERMETICITY.md](docs/CONTEXT-HERMETICITY.md)).
`--budget-usd N`, or `:budget-usd` under `:recipes NAME` or on a tier in your
user `cj.edn` (a project's cannot set it), caps what a recipe run spends:
Claude turns get `--max-budget-usd` with what is left and fail with
`:max-budget` when they reach it. In the recipes that run turns together
(`work-issues`, `plan-issues`, `summarize`, `extract` and the `research`
branches), a turn holds a share instead: what is left, neither spent nor
held by running turns, divided among the turns that can start alongside it
(`--concurrency` less the turns holding a share, and no more than the items
that have not started), and it gives back what it did not spend when it
ends, so turns running together stay within the cap. With `--concurrency 1`
the share is all that is left. `summarize` and `research` set aside a share
for their final merge or synthesis turn. Recipes that run several turns
stop with `:status :failed :error {:kind :budget}` before starting one once
the cap is spent, and results report `:budget {:limit :spent}`. Codex has no spend cap
and reports no cost, so the cap does not limit Codex turns (see
[CODEX-OPTIONS.md](docs/CODEX-OPTIONS.md#recipe-spend-budgets)).
The read-only recipes (`review-pr`, `ask`, `summarize`, `research`,
`plan-issue`, `triage`) give each Claude turn a turn limit (`review-pr` 80,
`plan-issue` and `triage` 60, `research` web turns 40, `ask` and `summarize`
30). `--max-turns N`, or `:recipes NAME {:max-turns N}` in a user or project
`cj.edn`, sets another from 3 to 200. A turn that reaches it fails with
`:error {:kind :max-turns}`, keeps its last text as `:text`, and the result
has a `:hint` naming both settings. Codex has no turn limit.
A turn has one of the capability sets in `clajent.cli.turn/capability-table`:
`#{}`, no tools (`extract`, `recall`, and the `research` planning and
synthesis turns); `#{:read}`, reading and searching the files (`ask`,
`summarize`, `triage`, `plan-issue`, `plan-issues`, `prepare-issue`'s
planning turn, `review-pr`); `#{:web}`, searching and fetching the web (the
`research` branches); `#{:read :web}`; or `#{:edit}`, a turn that edits its
worktree (`work-issue`, `work-issues`, `address-review`, `fix-ci`). A recipe declares
every capability its turns use as `:cj/capabilities` in its ns metadata, a
set of `:read`, `:web` and `:edit` (`research` declares `#{:web}`). `cj run`
checks the declaration before loading the recipe, refusing anything else
with `:invalid-recipe`, and grants it while the recipe loads and runs: a turn
whose set is not within it fails with `:capability-denied`. A recipe that
declares none is not checked. The table gives each set's Claude tools,
allowed tools, permission mode, strict MCP config and turn hooks, and Codex
sandbox, approval policy, web search and disabled features;
`clajent.cli.turn/capability-options` and `capability-handlers` give them to
a recipe's turn, with the recipe's own options, which may only tune the turn
(the tier's model tuning, its turn limit, session persistence, and Codex
features to disable as well); `merge-options` puts them over the tier's or
caller's options and keeps the Codex features either disables. A set without `:edit` keeps MCP servers out of
Claude turns, even with `--ambient`, and turns off Codex's connectors and
sub-agents, and without `:read` its shell and image viewing; Codex has no
tool list, so its other built-in tools stay on under the read-only sandbox.
A turn's `:context` in the result has its `:capabilities`, `cj doc NAME`
shows the declaration, and `cj doctor` lists each recipe's under
`:capabilities`, with an `:invalid-capabilities` warning for one `cj run`
would refuse.

A `#{}` turn can run as one direct API call instead of through a CLI: the
Anthropic Messages API for Claude, the OpenAI Responses API for Codex
(`clajent.rest`). Set `:engine :api` on the tier in your user `cj.edn`
(a project's cannot set it, since API calls are billed per token and a
plan covers CLI turns):

```clojure
{:tiers {:default {:provider :claude :model "MODEL" :engine :api}}
 :api {:claude {:key-command ["security" "find-generic-password" "-s" "anthropic-api-key" "-w"]}
       :prices {"MODEL" {:input 3 :output 15}}}}
```

The turn sends the recipe's prompt, its output schema (the Messages API's
`json_schema` output format for Claude, a strict JSON schema text format for
Codex), the tier's model and `max_tokens`, with no tools, no system prompt, no
thinking or sampling settings and nothing stored, through `clajent.http` with
no redirects. The key comes from `ANTHROPIC_API_KEY` or `OPENAI_API_KEY`, else
the output of `:api PROVIDER :key-command`, and never appears in results,
receipts or journals. The turn runs through the CLI as before, and the result's
`:warnings` says why, when there is no key, the key command fails, prints
nothing or runs past 30 seconds, the tier names no `:model` (as after
`--provider` picks another provider), or the model has no price. The result
has `:context {:mode :api}`, `:hooks :off`, `:usage` and `:cost-usd` from the
reply's token counts at the model's price (`clajent.rest/prices`, with
`:api :prices` over it, US dollars per million tokens). The built-in prices
are Anthropic's first-party prices for Claude models as of 2026-10-06
(`clajent.rest/prices-as-of`). There are no built-in OpenAI prices: a Codex
tier on `:engine :api` needs its model under `:api :prices`, with `:input`,
`:output` and `:cached-input`, and without one its turns run through the CLI
with the warning that names the model. A price entry is
`{:input :output}` with optional `:cached-input` (the input price when not
given) and
`:long-context {:above N :input :output}`, the prices of a turn whose prompt
has more than N tokens. With a budget, `max_tokens` is what the turn's share
can pay for after its input, counted at most at one token per byte, so the
turn cannot spend more; a share too small for that fails with `:budget`.
Errors keep their kinds, by the API's error type or code, else the HTTP
status: `:capacity` for a rate limit or overload (429, 503, 529),
`:usage-limit` for a billing or quota error (402), `:invalid-schema`, then
`:refused` when the model declined (with its `:category`), `:max-tokens` (or
`:max-budget` when the budget set the cap), and `:provider`. `cj doctor` lists
a bad `:api` or `:engine` under `:problems`.

`work-issue` and `work-issues` attach the project's `:stop` gate (`--no-gate` turns it off) and
report `:gate {:ran N :blocked N :last {...}}`; `review-pr` attaches
`deny-writes`, a `PreToolUse` hook that denies edit tools and Bash commands that
write (a second guard, not a sandbox). A turn's Stop hook uses the project's
`:stop :timeout-s` when set, else 600 seconds. Existing Claude `:settings` are
kept and their hook groups run alongside; settings given as a file path or JSON
text skip the turn hooks with `:hooks :skipped`. While a turn owns the Stop gate,
`CJ_TURN_HOOKS` tells the plugin's hook to skip it; commands the turn runs
inherit that variable, so a nested session started from the turn skips the
plugin's gate as well. Codex turns run without these hooks and report
`:hooks :unsupported`: per-run hooks through `-c` and their trust are
unconfirmed, and Codex's headless trust bypass would run every untrusted hook
(see [CODEX-OPTIONS.md](docs/CODEX-OPTIONS.md#per-run-hooks)).

### cj dash

`cj dash` serves a page on 127.0.0.1 (never another address) and prints its
URL as EDN; `--port N` picks the port (default a free one). The page is one
HTML file that runs ClojureScript in the browser through scittle and Reagent,
loaded from a CDN, with no build step. It subscribes to `/events`
(server-sent events) and redraws on each snapshot. `/snapshot.edn` serves the
same snapshot for scripts. The snapshot is rebuilt every 2 seconds and sent
when it changes. For each project it has:

- durable runs: id, recipe, status, the steps running now (or running when
  the run's process died), the wave of a `work-issues --plan` run, pending
  gates, the `:cost-usd` the completed steps stored, and the `--budget-usd`
  the run started with;
- turns from receipt files: recipe, provider and model, elapsed time, latest
  receipt and provider event, and `:running`, `:finished` or `:abandoned`;
  `:finished` means the turn's finish receipt arrived, and a finished turn
  also shows the provider's status (`:completed`, or `:failed`, `:cancelled`
  or `:timed-out` in red) with its error kind;
- worktrees with their claims and whether the claiming process is alive;
- open pull requests with author, checks and review state, the first 50 read
  with `gh` at most once a minute; a repository without a remote says so
  instead. A project lists the user's own first (by the login `gh api user`
  reports on their host, read at most once an hour), then others with
  failing checks or changes requested, then the rest, each most recently
  updated first and with those needing a look first among the user's own, up
  to 10, with a count of the others and a link to the repository's pull
  request page. `:dash {:pull-requests {:limit N :mine-only? true}}` in
  `~/.config/cj/cj.edn` changes the number (1 to 50), or lists only the
  user's own. When the login cannot be read, the project says so and lists
  its pull requests as if any could be the user's own;
- recent Claude and Codex sessions from the `cj recall` index (where, with
  the issue of an `issue-N-...` worktree, title, last activity), read at most
  once a minute after bringing the index up to date as `cj recall index`
  does; without pod-sqlite or an index the page says so instead.

A run stays on the page while it is running, waiting or interrupted, and for a
day after its last record; a project lists those in flight first, then its 5
most recently updated others, with a count of the rest. A finished or
abandoned turn stays for an hour after its last receipt. The projects are
those with a run or turn on the page, by the main checkout of their
repository (a turn in `REPO.worktrees/NAME` is `REPO`'s), each `--project
DIR`, and `:dash {:projects ["~/src/app"]}` in `~/.config/cj/cj.edn`.
`--workspace`, or `:dash {:workspace true}`, adds every Git checkout under
`~/Code/github.com/*/*`; `:dash {:workspace "/abs/root"}` names another
root. A project's `.cj/cj.edn` does not set `:dash`.

Projects with a running turn, a running or waiting durable run, or a pending
gate come first; then those with a run or turn on the page, a worktree
claimed by a live cj process, or a session active in the last day; then the
rest, each of which shows one line (worktrees, open pull requests) that
opens on click and stays open as the project moves. Within each group they
keep the order they were given in (`--project`, `:projects`, the workspace),
and the others follow by path. A strip at the top counts running turns,
waiting gates, interrupted runs and the user's own pull requests failing
checks (all that were read, listed or not) across projects, each linking to
the projects that have them.

Every endpoint answers GET and HEAD only, and only to a Host of 127.0.0.1 or
localhost on its port. The page's scripts are pinned with integrity hashes,
and its Content-Security-Policy allows only those scripts and connections
back to the dash. No endpoint writes. The dash never creates the recall
index; when one exists, it brings it up to date before reading sessions, as
`cj recall index` does. `cj doc clajent.cli.dash` describes the snapshot.

### cj watch

`cj watch` supervises durable runs without calling a model. Every `--every`
(default 60 seconds), or once with `--once`, it reads the durable runs that
started in the current project, or in each `--project DIR`, counting a run in
`REPO.worktrees/NAME` as `REPO`'s, as `cj dash` does, and:

- resumes a run whose owner process died without recording a stop (a crash,
  `kill -9`, power loss; the owner is gone by pid and start time, as
  `clajent.durable` checks) with `cj resume ID` in the directory it started
  in, as a child process with stdin closed and its output appended to
  `resume.log` in the run's directory. The run's restart limit and its
  `:on-interrupt` and `:on-failure` policies apply, so a run that keeps dying
  in a step stops with `:durable-restart-limit`, which the watch reports; it
  resumes only interrupted runs. A watch runs one pass at a time and starts
  one resume of a run at a time, and the run's owner lock refuses any other
  while one owns it. A resume that leaves the run where it was (its recipe or
  directory is gone) is reported and not tried again until the run's
  attempts change. So is a run after three resumes in a row that each died
  before starting a step, which the restart limit does not count.
- reports a run that was stopped on purpose once, as `:stopped` with its
  `cj resume ID` command, and does not resume it. A durable run's owner
  records the stop in its journal when it receives SIGINT, SIGTERM or SIGHUP:
  Ctrl-C, `kill`, a closed terminal, and also a logout or a clean shutdown,
  which send SIGTERM. `cj runs` shows the time as `:stopped-at`. Ctrl-C on a
  foreground `cj watch` reaches the resumes it started too, so they read as
  stopped.
- reports a running run whose journal, and its receipt file when it has one,
  have not grown for `--stall` (default 20 minutes), with the steps it is in.
  A turn with receipts on writes to the receipt file every minute, so turn
  receipts on (`:receipts {:file true}` in `cj.edn`) for a long turn not to
  read as stalled. The watch stops nothing unless `--restart-stalled` is
  given. Then it stops the run's owner when that is a cj process (`bb` with
  `-m clajent.cli` after only `--config`, `--deps-root` or `-cp` and their
  values, as `bin/cj` and cj's launchers run it) or a resume the watch
  started, never a REPL or another host: SIGTERM, so cj stops its provider
  turns, then SIGKILL
  for it and its descendants after 10 seconds. It resumes the run even when
  the stop left it failed or cancelled, unless it failed with
  `:durable-restart-limit` or `:durable-interrupted`; the stop counts against
  the restart limit of the step it was in.
- reports each gate waiting for an answer with its message, choices and the
  `cj respond ID 'GATE' CHOICE` command.

Each event is one EDN line on stdout: `{:event :resumed ...}`, `:completed`
and `:failed` (with `:kind`, such as `:durable-restart-limit`) for a run the
watch resumed, `:resume-failed`, `:stopped`, `:stalled`, `:restarted`,
`:restart-failed` and `:waiting`, each with `:at`, `:id`, `:recipe` and
`:cwd`. A watch reports
each one once; a new watch, and each `--once`, reports what is current again.
`--notify CMD` runs `sh -c CMD` for each event with the event as EDN on stdin,
such as `--notify 'cat >> ~/cj-events.edn'` or a script that shows a desktop
notification; a command that fails or runs past 30 seconds is reported on
stderr. A resume keeps running when the watch exits.

`cj watch --install` writes a login agent that runs `cj watch` with the same
options and the projects as absolute paths: a launchd agent
(`~/Library/LaunchAgents/io.github.joshrotenberg.cj-watch.plist`) on macOS, a
systemd user unit (`~/.config/systemd/user/cj-watch.service`) on Linux. It
gets `PATH`, `XDG_STATE_HOME`, `XDG_CONFIG_HOME`, `CJ_HOME` and `CJ_BIN` as
they are when it is installed, appends its output to
`$XDG_STATE_HOME/cj/watch.log` (default `~/.local/state/cj/watch.log`), runs
again when it exits, and leaves its resumes running when it is stopped. It
starts at the next login; the EDN report has `:start`, the command that
starts it now, and `:remove`, the command that removes it. In a REPL,
`clajent.cli.watch/watcher` and `pass!` run the same passes under
`clajent.schedule`; `cj doc clajent.cli.watch` shows how.

## The library

Every namespace takes explicit inputs (an absolute `:cwd`, a store root, a
request map) and returns plain data. Requiring a namespace starts nothing.

### Agent turns

`clajent.core` runs one turn of `claude` or `codex` and returns a terminal map.

```clojure
(require '[clajent.core :as agent])

(def request
  {:provider :claude
   :cwd "/absolute/existing/directory"
   :prompt "Answer in one sentence. What is 2 + 2? Do not use tools."
   :timeout-ms 120000
   :provider-options {:tools [] :permission-mode "dontAsk" :max-turns 3}})

(agent/plan request)               ; validate and inspect; launches nothing
(def turn (agent/start! request))  ; derefable handle
(agent/snapshot turn)              ; small printable progress map
(agent/events turn)                ; the turn's events so far, no callback needed
@turn                              ; terminal result
;; (agent/cancel! turn)
;; (agent/run! request)            ; start and wait in one call

(def chat (agent/conversation (dissoc request :prompt)))
@(agent/turn! chat "Pick a number.")  ; each turn resumes the previous turn's session
@(agent/turn! chat "Double it.")
```

For Codex use `:provider :codex` with native options such as
`{:sandbox "read-only" :approval-policy "never"}`. `:context {:mode :hermetic
:house-rules [...] :instructions [...]}` runs the turn without ambient context
from the machine and with those files given explicitly; see
[CONTEXT-HERMETICITY.md](docs/CONTEXT-HERMETICITY.md). Results carry `:status`
(`:completed`, `:failed`, `:cancelled`, `:timed-out`), `:text`, `:data` (when
`:output-schema` was given), `:session`, `:usage`, `:cost-usd`, and `:error`.
`:completed` means the provider finished the turn, not that the work is correct.
Request fields, events, errors, and limits are in [docs/API.md](docs/API.md);
provider options are in [CLAUDE-OPTIONS.md](docs/CLAUDE-OPTIONS.md) and
[CODEX-OPTIONS.md](docs/CODEX-OPTIONS.md).

### Owned sessions

`clajent.session` keeps a Claude duplex or Codex app-server connection open for
several turns, with native interrupts and explicit cleanup.

```clojure
(require '[clajent.session :as session])

(let [opened (session/open! {:provider :claude :cwd "/absolute/existing/directory"
                             :provider-options {:tools [] :permission-mode "dontAsk" :max-turns 3}}
                            5000)]
  (when (= :opened (:status opened))
    (let [handle (:handle opened)]
      (try
        (session/await-turn (session/start-turn! handle {:prompt "Reply exactly FOUR."}) 90000)
        (finally (session/close! handle))))))
```

With `:follow-up-limit n` in the opening request, `start-turn!` on a busy session
queues up to n follow-up turns that start in order as the turn ahead settles;
`cancel-turn!` removes one before it starts. Codex openings also need
`:initialization` and `:thread-timeout-ms`; see
[UNIFIED-SESSIONS.md](docs/UNIFIED-SESSIONS.md),
[CLAUDE-DUPLEX.md](docs/CLAUDE-DUPLEX.md), and
[CODEX-APP-SERVER.md](docs/CODEX-APP-SERVER.md).

### Work contracts

`clajent.work` pairs a prompt with checks. `work/prepare` renders a request from
a definition and input without I/O; `work/check` checks a finished result and
returns an accepted, rejected, error, or not-evaluated report. A checker returns
nil to pass or plain problem data to reject.

```clojure
(require '[clajent.work :as work])
(def text-work {:id :literal/reply
                :prompt (constantly "Reply exactly FOUR. Do not use tools.")
                :output {:check #(when-not (= "FOUR" %) {:expected "FOUR"})}})
(def prepared (work/prepare-session text-work {} {}))
;; send (:request prepared) with session/start-turn!, then:
;; (work/check-session text-work {} result)
```

`bb -m clajent.managed-work` prints a prepared request without starting a provider.

### Git and GitHub as data

```clojure
(require '[clajent.git :as git] '[clajent.gh :as gh])
(git/status "/absolute/project")
(git/log "/absolute/project" {:n 5})
(git/diff-stat "/absolute/project" "HEAD~1")
(gh/issue-view 101 {:cwd "/absolute/project"})
(gh/pr-checks 42 {:cwd "/absolute/project"})
```

Git calls take an absolute directory; GitHub calls take `:cwd` and use `gh`'s
existing authentication. GitHub JSON keeps string keys; check summaries use
keywords. `clajent.worktree` creates, lists, claims and removes git worktrees,
so that each agent that writes has its own checkout:

```clojure
(require '[clajent.worktree :as worktree])
(worktree/with-worktree "/absolute/project" {:branch "fix-17" :what "my job"}
  (fn [{:keys [path]}] (git/status path)))
(worktree/list "/absolute/project")
```

See [AGENT-TOOLS.md](docs/AGENT-TOOLS.md).

### Tasks and scheduling

`clajent.run` owns a workflow with named tasks, events, cancellation, and input
gates; `clajent.task` runs and fans out steps; `clajent.schedule` repeats them.

```clojure
(require '[clajent.run :as run] '[clajent.task :as task])
(defn batch [ctx issues]
  (task/map! ctx {:concurrency 3}
             (fn [ctx issue] (task/run! ctx {:key [:issue issue]} (fn [_] {:issue issue})))
             issues))
(def handle (run/start! {:name "issues"} #(batch % [101 102 103])))
(run/await handle 1000)
(run/events handle)
```

`clajent.durable` journals a run's steps under a root you choose, so a rerun
after a crash skips completed steps and human gates can be answered later.

Schedules prevent overlap, coalesce missed occurrences, and pause after a
failure. See [WORKFLOWS.md](docs/WORKFLOWS.md) and [RECOVERY.md](docs/RECOVERY.md);
`bb -m clajent.workflow` runs a three-issue example without providers or GitHub.

### Subprocesses

`clajent.proc` owns one direct child with explicit argv and cwd, bounded output,
deadlines, and cancellation. `task/process!` wires one into a workflow. See
[PROCESSES.md](docs/PROCESSES.md) and `bb -m clajent.process-example "$PWD"`.

### HTTP

`clajent.http` makes bounded HTTP requests and serves HTTP, as plain data over
http-kit.

```clojure
(require '[clajent.http :as http])
(def page (http/request {:url "https://example.com/" :timeout-ms 10000}))
(http/html-text (:body page))
(def server (http/serve! {:handler (fn [request] {:status 200 :body (:path request)})}))
(http/stop! server)
```

`request` returns `{:status :headers :body :bytes :truncated? :url :redirects
:elapsed-ms}` for every status and throws `ex-info` with `:kind` for refusals,
timeouts and transport errors. It has connect and total timeouts, a response
byte cap and a redirect limit, and by default reaches only `https` URLs whose
hosts resolve to public addresses, checking each redirect target again.
`serve!` binds to 127.0.0.1 by default, bounds request bodies, and streams
server-sent events. See [HTTP.md](docs/HTTP.md).

### Direct API turns

`clajent.rest/run!` runs one turn as a request to the Anthropic Messages API
(`:claude`) or the OpenAI Responses API (`:codex`), with no tools, no system
prompt and no session, and returns a result shaped like `clajent.core/run!`'s.

```clojure
(require '[clajent.rest :as rest])
(rest/run! {:provider :claude :model "MODEL" :api-key (System/getenv "ANTHROPIC_API_KEY")
            :prompt "Name the capital of France."
            :output-schema {"type" "object" "additionalProperties" false
                            "required" ["city"] "properties" {"city" {"type" "string"}}}
            :price {:input 3 :output 15}})
;; => {:status :completed :data {"city" "Paris"} :usage {:input-tokens 410 :output-tokens 20}
;;     :cost-usd 0.00153 :context {:mode :api} ...}
```

`price`, `cost` and `budget-max-tokens` price a turn and cap its output at
what a budget can pay for; `prices` is the built-in table, Claude models only,
as of `prices-as-of`. An OpenAI model's price is the caller's to give, with
`:input`, `:output` and `:cached-input`. The `run!` docstring lists the
options and error kinds.

### Project checks

`clajent.checks` has the steps a project's `cj run check` recipe needs: run a
command and keep the tail of its output plus the lines naming failures
(`clojure-test-failures`, `cargo-failures`), find the repository root, scan
tracked files for em dashes, check commit subjects and attribution lines, and
check relative Markdown links. `run-steps` runs them in order and returns
`{:ok? :failed :skipped :steps}`. `summary` cuts that report down for reading:
a passing step keeps `:ok?` and its test `:counts` (from clojure.test's and
cargo test's summary lines), and a failing step keeps its `:failures` and the
last 2000 characters of its output.

```clojure
(require '[clajent.checks :as checks])
(let [root (checks/repo-root "/absolute/project")]
  (checks/run-steps
   [[:test #(checks/command root ["bb" "test"] {:failures checks/clojure-test-failures})]
    [:links #(checks/broken-links root)]
    [:commits #(checks/commit-messages root {:base "origin/main"})]]))
```

`cj skills examples` has a complete check recipe.

### History, recall, and context

- `clajent.history` saves finished agent or workflow results under a root you
  choose and queries them by kind, status, provider, session, and time.
  [HISTORY.md](docs/HISTORY.md), `bb -m clajent.history-example`.
- `clajent.recall` reads Claude and Codex session archives: list, look up by ID,
  read a window, search text. [RECALL.md](docs/RECALL.md),
  `bb -m clajent.recall-example "$PWD"`.
- `clajent.recall-index` keeps a SQLite FTS5 index of those archives through
  pod-sqlite: incremental refresh, ranked search, session listing.
  [RECALL.md](docs/RECALL.md#index).
- `clajent.context` stores selected observations and versioned briefs and
  queries them by scope and text. [CONTEXT.md](docs/CONTEXT.md),
  `bb -m clajent.context-example`.

## Development

Requirements: Babashka 1.13.225 or later, or JDK 17+ with the Clojure CLI;
Python 3 for the synthetic CLI doubles used by tests; `git`; pod-sqlite for the
recall-index tests that `cj run check --require-pod` runs
([RECALL.md](docs/RECALL.md#cj-recall) gives the install command). Live runs
need `claude` and/or `codex` on PATH and logged in.

```sh
bb test                    # Babashka
clojure -Srepro -M:test    # JVM
bb tasks                   # other tasks, including opt-in live tests
```

Tests never start a real provider: provider and `gh` tests use Python doubles
and temporary repositories. Live tests are opt-in and spend provider usage; see
[LIVE-TESTS.md](docs/LIVE-TESTS.md). [DEVELOPMENT.md](docs/DEVELOPMENT.md) covers
the workflow and [PORTABILITY.md](docs/PORTABILITY.md) the JVM and Babashka
differences. [TOOLBOX.md](docs/TOOLBOX.md) describes the `bb review:*` tasks, and
`examples/clajent/repl.clj` runs the same review with both providers.

Application work (a dashboard) is parked on the `apps-paused` branch; see
[PARKED-APPS.md](docs/PARKED-APPS.md).
