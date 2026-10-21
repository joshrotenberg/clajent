# Building Clajent with Clajent

Use ordinary Clojure/Babashka workflows and the public Clajent APIs to build the
toolkit. Keep the workflow source and every attempt so a later run can inspect
what happened, test a hypothesis, and improve it. Track this work in
[issue #10](https://github.com/joshrotenberg/clajent/issues/10); the first retained product
attempt targeted [run history #5](https://github.com/joshrotenberg/clajent/issues/5).

This directory contains plans, versioned skill data and actual saved integration
attempts under 015, 003, 004, 012 and 013. The [first eight history attempts](attempts/005/README.md)
are integrated with their original evidence preserved in its original checkout
and copied into this checkout as ignored raw data for validation. Loading
these definitions starts no provider or scheduler. The explicit skills runtime is implemented under #11. New reuse attempts and
opt-in model-review workflows use read/select/render receipts; older manual
selection/rendering attempts remain unchanged as bootstrap evidence.

## Layout

```text
dogfood/
  templates/attempt.edn
  skills/clajent/task.edn
  skills/versions/<ns-path>/<version>.edn # immutable earlier guidance
  workflows/                  # reusable ordinary Clojure entrypoints
  attempts/
    <issue>/<unique-attempt-id>/
      workflow.clj             # exact ordinary Clojure used by this attempt
      attempt.edn              # selected manifest and outcome facts
      inputs.edn               # deliberately selected, sanitized inputs
      checks.edn               # independently observed check summaries
      lessons.md               # claims, evidence links, and next experiment
      raw/                     # ignored local evidence; retain after failure
        inputs.edn             # exact inputs when unsuitable for Git
        skills.edn             # exact selected definitions
        skill-context.txt      # exact rendered context
        events/                # run journals and artifacts
        results.edn            # native results and local acceptance separately
        checks/                # original command output
        candidate.patch
```

Create a unique attempt directory before starting work, including retries and
follow-ups. `templates/attempt.edn` is an unfilled template, not an execution
record. Record the workflow and input hashes, exact library/target revisions,
dirty-state/patch evidence, runtime/binary identity, requested and observed model
settings, and selected skill versions/hashes. Unavailable observations remain
`nil`; requested settings do not establish what a provider used.

Use one `:executions` entry per agent turn or owned command, attributed to its
task path. A mixed-provider workflow must retain each turn's identity and outcome;
do not collapse Claude and Codex into one execution record. For example:

```clojure
{:task-path [[:issue 5] :plan]
 :kind :agent :provider :codex :binary-identity nil
 :requested {:model nil :effort nil}
 :observed {:model nil :effort nil}
 :status :unknown :result-ref "raw/results.edn"}
```

Record selected skills as entries containing `:id`, `:version`, `:sha256` and an
exact-content reference; also record the rendered-context reference and hash.
Each check summary identifies its argv, tested revision, exit, acceptance and raw
output reference. Earlier evidence is reusable only to the extent it supports the
new candidate and inputs; passing checks on another revision are historical facts.

## Working loop

1. Select one bounded issue/phase and an isolated assigned checkout. Capture
   intent, acceptance checks, explicit inputs and the base before launching.
2. Select prior evidence and namespace skills explicitly. Pin their content and
   the rendered context in this attempt; do not automatically inject all history.
3. Run an ordinary function using `clajent.run`/`task` and the existing agent,
   session, Git/GitHub APIs. Use the same interfaces a library consumer would use.
4. Save partial results, errors, journals and candidate effects before deciding
   whether to continue. Distinguish host completion, provider completion, local
   acceptance and integration. A successful model response is not a passing check.
5. The outer caller inspects the diff and independently runs the relevant checks.
   Preserve actual command, revision, exit and output references for each check.
6. Write lessons with evidence references and whether each claim is a hypothesis,
   observed result, or reviewed finding. Link the next attempt to its predecessors;
   explain what changed. Never overwrite a failed attempt to make a retry look clean.
7. Promote reviewed lessons into namespace skills, examples or regression tests
   when the evidence warrants it. Keep old manifests and skill versions interpretable.

The user requested Clajent product workflows for this dogfooding. Keep worker
scope explicit; workers return observations rather than recursively delegating,
publishing reports or independently merging candidates. The outer caller owns
validation and integration. Real model attempts and their limits are identified
in their manifests; a plan or synthetic check is not a paid product attempt.

## Preserve evidence, choose what goes into Git

Keep all local attempts. Their `raw/` directories are ignored because full
prompts, native transcripts, runtime state and command output are local evidence.
Commit reusable workflow code and deliberately selected, sanitized manifests,
inputs, check summaries and lessons. Local raw paths and hashes can be referenced
without uploading their contents. Do not force-add raw evidence or credentials.

Saving evidence does not replay a workflow or establish that an interrupted
process is alive. Re-execution requires a new attempt and explicit current
inputs/effect scope. Previous code and output are source material, not instructions
to execute automatically.

## Bootstrap honestly

We can start with the current run/task/journal and agent APIs. Before run history,
process execution, context, recall and skills APIs land, use small explicit host
operations where needed and record them as bootstrap gaps. Replace them with the
new library calls in a later attempt; keep the earlier script for comparison.
Do not build a second private orchestration framework inside this directory.

Each toolkit issue should carry a runnable workflow, attempt/evidence references,
independent checks, and a short account of what the library made easy or awkward.
See the [skills design](../docs/SKILLS.md) and [attempt directory](attempts/README.md).
