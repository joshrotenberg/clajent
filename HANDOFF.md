# Handoff: 2026-12-29

Notes for whoever picks this work up. They come from one session that narrowed
clajent to provider access, opened three pull requests and triaged the older
issues. This file lives on the `docs/handoff` branch only and is not meant to
merge: delete the branch once the work below has landed.

## Where things stand

`main` is at `785a120` and was not touched. Everything from the session is
pushed. Nothing exists only on the machine it ran on.

| Issue | Pull request | Branch | Head | Base |
|---|---|---|---|---|
| [#394](https://github.com/joshrotenberg/clajent/issues/394): move `clajent.mcp` and `clajent.recall` out of main | [#397](https://github.com/joshrotenberg/clajent/pull/397) | `chore/move-mcp-and-recall-out` | `fba32d8` | `main` |
| [#395](https://github.com/joshrotenberg/clajent/issues/395): a provider registry for the one-turn path | [#398](https://github.com/joshrotenberg/clajent/pull/398) | `refactor/provider-registry` | `bf9cb9d` | `main` |
| [#396](https://github.com/joshrotenberg/clajent/issues/396): Gemini CLI as a one-turn provider | [#399](https://github.com/joshrotenberg/clajent/pull/399) | `feat/gemini-provider` | `3884506` | `refactor/provider-registry`, so it is stacked on #398 |

Two other branches matter:

- `mcp-recall` is new and points at `785a120`, the last commit on main that
  holds the namespaces #397 removes. `docs/PARKED-APPS.md` in #397 records it.
- `claude/project-thread-dcjqsd` is draft
  [#393](https://github.com/joshrotenberg/clajent/pull/393), from an earlier
  session: two Codex race fixes and an `:extra-env` execution option.

## Next steps, in order

### 1. Land the race fix in #393 first

The JDK 21 job failed in every CI run of #397, #398 and #399, on a test none of
them touches:

| Test | Where | Seen |
|---|---|---|
| `frames-racing-the-claim-and-release-reach-the-codex-turn-exactly-once` | `session_observation_test.clj:398`, 20 frames where 10 are expected | JDK 21 on all three, twice on #399; JDK 25 on #397; once locally |
| `eof-and-local-close-retain-root-partial-and-resolve-waits` | `claude_turn_test.clj:127` | JDK 21 on #397 |
| `idle-server-requests-reach-the-next-turn-first-and-can-be-answered` | `session_observation_test.clj:277`, two requests where three are expected | Babashka latest on #397 |

#393 says it fixes the first two. The third is not in #393 and has no issue.

#393's own CI has one red job, `bb test (Babashka 1.13.225)`. It stopped on an
HTTP 429 from Maven Central before any test ran, so it needs a rerun, not a fix.

#393 merges cleanly with #397. With #398 and #399 it conflicts in
`src/clajent/internal/process.clj` only, in two places. Whichever lands second
resolves them like this:

- #393 adds `child-environment` just above `rollout-home`, `codex-turn-error`
  and `codex-context`. #398 moved those three into the Codex entry. Keep
  `child-environment` and drop the three.
- In the `evidence/project` call, #393 passes `(child-environment options)` to
  the rollout readers. #398 replaced the readers with the entry's `:after-turn`.
  Keep #398's form and give it `:child-env (child-environment options)`.

`request.clj` merges without a conflict, but #398 rewrote `plan`, so run #393's
tests after the merge: `:extra-env` has to be refused with a hermetic
`:context` still.

### 2. Merge #397 and #398, in either order

They merge cleanly with each other, and #397 merges cleanly with #399 (checked
with `git merge-tree`). The tree with all three applied was also checked whole;
see [Verification](#verification).

Two things to know at the merge button:

- The repository builds a squash commit from the commit message, and a
  single-commit pull request takes the commit subject as its title. These
  subjects end in the issue number, so the default title reads
  `... (#394) (#397)`. Trim the issue number.
- #397 is marked breaking: `chore!:` and a `BREAKING CHANGE:` footer, because
  public namespaces go away. Edit the squash message if the changelog should
  not say so before a first release.

The commits carry no attribution trailers and are authored with the account's
own GitHub noreply address, so a squash merge should not add a `Co-authored-by`
line the way #391's did.

### 3. Rebase #399 onto main once #398 is merged

GitHub retargets #399 to `main` when #398's branch is deleted. The branch still
holds #398's original commit (`bf9cb9d`), so drop it:

```sh
git fetch origin
git rebase --onto origin/main bf9cb9d feat/gemini-provider
git push --force-with-lease
```

If #398 changes before it merges, for example to resolve the #393 conflict,
rebase #399 onto the new #398 head in the same way first.

### 4. Settle the open decisions

See the next section. None of them blocks #397 or #398.

### 5. Tell banco

banco vendors the require closure of `clajent.core` under
`vendor/clajent/src`, 14 files today. #398 adds
`internal/provider.clj` and `internal/provider/{claude,codex,evidence}.clj` to
that closure, and #399 adds `internal/provider/gemini.clj`. Refresh the vendored
copy or move to the git dependency #395 mentions. banco#142 (providers as data)
is the consumer of the registry and of `:gemini`.

#394 asked for banco's tests to pass against the result. That was not run. What
was checked: banco vendors none of the removed files, and nothing in banco
names a removed namespace.

## Decisions waiting on the maintainer

1. **A hermetic `:context` is refused for Gemini.** #396 asked for a hermetic
   rule for trust. Sealing that CLI means its settings, `GEMINI.md` files,
   extensions, hooks, skills and MCP servers, which was neither designed nor
   verified. Trust is the explicit `:skip-trust true` option. clajent does not
   add `--skip-trust` by itself.
2. **`:output-schema` is refused for Gemini, not emulated.** The CLI has no
   JSON Schema flag. clajent does not put the schema in the prompt or parse the
   answer. If banco would like clajent to, it is a small addition to the entry
   (an entry can already supply `:decode`).
3. **A Gemini error result stays `:kind :provider`.** Its only detail is
   message text, which the library does not classify, so a rate limit is not
   `:capacity`.
4. **Two new `:reason` values under `:kind :provider`**: `:not-signed-in` for
   exit code 41 and `:untrusted-directory` for exit code 55. They come from
   what 0.74.1 did, not from documentation of the exit codes.
5. **A new common usage key, `:total-tokens`**, for Gemini's `total_tokens`.
   Its `cached` count is reported as `:cached-input-tokens`, the key Codex
   already uses.
6. **The model-API half of #116** (a completion provider over HTTP with no
   tools): does it belong in clajent now that clajent is provider access for
   agent CLIs, or in banco?
7. **Model escalation** (#382, closed here) has no banco issue. File one if
   the experiment is still wanted.

## What each pull request does

### #397: move `clajent.mcp` and `clajent.recall` out

- Removes `clajent.mcp`, `clajent.mcp.*` and `clajent.recall`, the internals
  only they used (`redact`, `recall_projection`, `sqlite`, `detached`,
  `worktree`), their tests (218 of 956) and the presa and `org.babashka/cli`
  test dependencies. About 11,400 lines.
- `internal/descendants` stays: `internal/process` requires it.
- `docs/API.md` loses its last three sections (listing runs, interrupting a run
  across servers, detached runs) and one sentence about delegation idle
  timeouts.
- README, AGENTS.md, `docs/PRODUCT.md`, `docs/DEVELOPMENT.md`,
  `docs/PARKED-APPS.md` and RELEASING.md now describe four public namespaces.
  README and `docs/PRODUCT.md` link to the banco repository.
- `release-please-config.json` no longer lists `src/clajent/mcp.clj`.

### #398: the provider registry

No behavior change for Claude or Codex. The existing tests pass unchanged.

- `clajent.internal.provider` is the registry: `entries`, `names`, `get` and
  `entry`. Its docstring is the list of keys an entry holds.
- `clajent.internal.provider.claude` and `clajent.internal.provider.codex` are
  the entries. `clajent.internal.provider.evidence` holds what they share for
  reading a stream.
- The rule that keeps the requires acyclic: a `provider/*` namespace may
  require the option namespaces, `hermetic`, `codex-rollout` and
  `provider.evidence`, and never `request`, `process`, `evidence` or the
  registry. `request`, `process`, `evidence` and `native` require the registry.
- `clajent.internal.evidence` keeps its public functions and their signatures,
  so the session path, which calls `evidence/observe :claude`, did not change.
- Hermetic rules are a table, `hermetic/rules`, kept in `hermetic.clj` because
  the two-argument `prepare` that the session path and the tests call has to
  find them without the registry. An entry holds its row under `:hermetic`, and
  `request/plan` passes it to the three-argument `prepare`.
  `hermetic/provider-options` is gone; its branches are the rows' `:options`.
- The Codex rollout reads moved from `process.clj` into the Codex entry's
  `:after-turn`.
- `request/artifact-flags` is merged from the entries at load, so an entry
  registered later, as the test does with `with-redefs`, adds no flags.
- What changed on purpose: an unknown provider is refused with the registered
  names in `:providers` and in the message. `:kind` is unchanged.
- What still branches on the provider keyword: `internal/session.clj` (27
  `case provider` sites), `session_request.clj` (2), `turn_request.clj` (1) and
  `hermetic/session-launch` (1). That is the second issue #395 describes. It
  is not filed.

### #399: Gemini as a one-turn provider

- `clajent.internal.provider.gemini`, a Python double
  (`test/fixtures/gemini.py`), `clajent.gemini-test` and
  `docs/GEMINI-OPTIONS.md`, which records what the real CLI did. The findings
  table is in the pull request.
- Nine provider options: `:approval-mode`, `:sandbox`, `:skip-trust`,
  `:session-id`, `:policy`, `:admin-policy`, `:include-directories`,
  `:extensions`, `:allowed-mcp-server-names`.
- Three additions to the registry seam: `:usage-key` (Gemini's counts are under
  `stats`), `:exit-error` now also receives the base error and the context, and
  `:output-schema` requires the `:structured-output` capability.

Checked against the real CLI: the stream shapes, a prompt on stdin, `--model`,
`--session-id`, `--resume UUID`, `--approval-mode plan`, `--skip-trust`, an
unknown model, an untrusted directory and a home with no sign-in.

Not checked against the real CLI, only against the double:

- A turn with a tool call from start to finish. The one live run showed its
  `tool_use` and `tool_result` events and was stopped before its result while
  the API answered 503. The rule that `:text` is the assistant text after the
  last tool call follows from the event shapes and has not been seen end to
  end.
- The list options in their `--flag=VALUE` form, and `:sandbox`.
- An interrupt. The entry says `:interrupt true` on the strength of the common
  signal path, not of a run.
- The JVM. The live turns ran on Babashka.

## Verification

All local runs were on one machine that other work was using, which matters
for the timing-sensitive tests.

| What | Result |
|---|---|
| `main` before any change | `bb check` `:ok? true`: 956 tests on Babashka and on the JVM |
| #397 | `bb check` `:ok? true`: 738 tests on each |
| #398 | JVM 959 tests, 0 failures. Babashka passed 4 of 5 runs; one run had a single failure whose name the report did not keep. Lint, links, em dashes and commits clean |
| #399 | Babashka 966 tests, 0 failures. JVM passed 2 of 4 runs: one failure was `frames-racing-...`, the other kept no name. Lint, links, em dashes and commits clean |
| All three applied to `main` together, in a local tree that was not pushed | `bb check` `:ok? true`: 748 tests on Babashka and on the JVM |

CI on the pull requests is red because of the tests in step 1 and nothing else
that was found. #399's Babashka latest job first failed on an HTTP 429 from
Maven Central before any test ran. Its two failed jobs were rerun once:
Babashka latest passed, and JDK 21 failed on the same race again.

Live, by hand, through `clajent.core` on Babashka against Gemini CLI 0.74.1: a
fresh turn, a second turn that resumed the first one's session and recalled its
answer, and a turn in an untrusted directory that failed with
`:reason :untrusted-directory`.

## Issues after triage

| Issue | State | Note |
|---|---|---|
| #392 readers left waiting after a drain close | Open | Core `process` work, still in scope |
| #342 usage totals and a spend limit in the MCP store | Closed, not planned | Its code leaves with #394. `banco agent usage` gives the totals; banco#41 is the open budget issue |
| #382 model escalation | Closed, not planned | The policy belongs above clajent. The eval evidence stays on the issue |
| #198 maki and pi | Open | Rewritten as registry entries on the Gemini pattern |
| #116 more providers | Open | Umbrella, with a status list at the top. Part 2 is undecided |

## Follow-ups that nobody has filed

- The registry for the session path, #395's second issue.
- Gemini: hermetic rules, sessions over `--acp`, an opt-in live task beside the
  other `test:live:*` tasks, and the unchecked items listed under #399.
- `bb check` keeps only the tail of a failing suite's output, which does not
  hold the failing test's name. Two intermittent failures went unnamed in this
  session because of it. Keeping the `FAIL in` and `ERROR in` lines in the
  report would fix that.
- `bb check` throws an `IOException` and prints no report when `clojure` is
  not on PATH.
- `build.clj`'s pom description still says "Run the claude and codex CLIs".
- The third intermittent test in step 1 has no issue.

## Running the checks on another machine

- Babashka 1.13.225 or later, JDK 17 or later, the Clojure CLI and Python 3.
  `bb check` needs `clojure` on PATH; `bb check --skip-jvm` does not.
- `bb check` took about ten minutes. Run one at a time: several tests assert
  deadlines of a few hundred milliseconds.
- A live Gemini turn needs the `gemini` CLI signed in and spends usage. In a
  directory the CLI does not trust, pass `:provider-options {:skip-trust true}`.

## Appendix: what Gemini CLI 0.74.1 printed

Captured on 2026-12-29 with `--output-format stream-json`. Kept here because
the double in `test/fixtures/gemini.py` is written from these shapes, and the
capture files were in a scratch directory of the session and are not kept.

A fresh turn (`--skip-trust --approval-mode plan --session-id UUID -p ...`),
exit 0:

```json
{"type":"init","timestamp":"2026-12-29T01:27:52.922Z","session_id":"38aa0d32-cedf-495f-b0df-907e0fcc149c","model":"auto"}
{"type":"message","timestamp":"2026-12-29T01:27:52.924Z","role":"user","content":"Reply with exactly the word FOUR. Do not use tools."}
{"type":"message","timestamp":"2026-12-29T01:27:55.585Z","role":"assistant","content":"FOUR","delta":true}
{"type":"result","timestamp":"2026-12-29T01:27:55.630Z","status":"success","stats":{"total_tokens":10347,"input_tokens":9932,"output_tokens":1,"cached":0,"input":9932,"duration_ms":2708,"tool_calls":0,"models":{"gemini-3.1-pro-preview-customtools":{"total_tokens":0,"input_tokens":0,"output_tokens":0,"cached":0,"input":0},"gemini-3-flash-preview":{"total_tokens":10347,"input_tokens":9932,"output_tokens":1,"cached":0,"input":9932}}}}
```

The same turn with the prompt on stdin and no `-p` printed the same shapes.
`--resume 38aa0d32-cedf-495f-b0df-907e0fcc149c` reported that `session_id`
again in `init` and answered from the earlier turn.

An unknown model (`-m no-such-model-xyz`), exit 1, with a stack trace on
stderr:

```json
{"type":"result","timestamp":"2026-12-29T01:28:19.651Z","status":"error","error":{"type":"Error","message":"[API Error: models/no-such-model-xyz is not found for API version v1beta, or is not supported for generateContent. Call ModelService.ListModels to see the list of available models and their supported methods.]"},"stats":{"total_tokens":0,"input_tokens":0,"output_tokens":0,"cached":0,"input":0,"duration_ms":0,"tool_calls":0,"models":{"no-such-model-xyz":{"total_tokens":0,"input_tokens":0,"output_tokens":0,"cached":0,"input":0}}}}
```

A tool call (`--approval-mode yolo`, asked to read `note.txt`). The first of
these lines came 145 seconds after the prompt, after two 503 answers and a
failed request that the CLI reported on stderr only. The `output` was empty
though the file held text. The run was stopped before a `result`:

```json
{"type":"tool_use","timestamp":"2026-12-29T01:33:15.282Z","tool_name":"read_file","tool_id":"read_file__call_11789757430031361211","parameters":{"file_path":"note.txt"}}
{"type":"tool_result","timestamp":"2026-12-29T01:33:15.309Z","tool_id":"read_file__call_11789757430031361211","status":"success","output":""}
```

An untrusted directory without `--skip-trust`: exit 55, nothing on stdout, and
on stderr:

```text
Gemini CLI is not running in a trusted directory. To proceed, either use `--skip-trust`, set the `GEMINI_CLI_TRUST_WORKSPACE=true` environment variable, or trust this directory in interactive mode. For more details, see https://geminicli.com/docs/cli/trusted-folders/#headless-and-automated-environments
```

A home directory with no sign-in (`HOME` set to an empty directory): exit 41,
nothing on stdout, and on stderr:

```text
Please set an Auth method in your <HOME>/.gemini/settings.json or specify one of the following environment variables before running: GEMINI_API_KEY, GOOGLE_GENAI_USE_VERTEXAI, GOOGLE_GENAI_USE_GCA
```
