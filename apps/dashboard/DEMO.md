# Electric project dashboard

Project tiles show recent work, current work, next steps and attention items.
Open a project, then a work item, for detail and history. The manager panel stays
available at each level. Real provider activity and saved notes live on the server;
navigation and unsent drafts live in each browser.

The Team dashboard project now runs a persistent Claude lead through Clajent's
public API. The earlier Clajent assessment and its results are retained separately.
There is no authentication. The server binds to 127.0.0.1 only.

## Run and inspect

Requires Java 17+, Clojure CLI, installed/authenticated Claude Code and Codex, and
the root Clajent library referenced by the relative dependency in deps.edn. From this directory:

```sh
clojure -Srepro -X:build:prod build-client
clojure -Srepro -M:prod -m prod
```

Open http://127.0.0.1:4313/#/p/dashboard. From the Clajent repository root,
`bb dashboard:build`, `bb dashboard:test` and `bb dashboard:serve` operate this app.
Set `CLAJENT_PORT` to use another loopback port for a candidate checkout. Importing or
building namespaces does not start the scheduler or make provider calls. Server
startup activates the persisted schedule. Merely opening a browser launches nothing.

This uses the official Electric v3 starter at
`1a184169bb89fcbdd46cac446a78b23e768eabfc`, retaining its MIT-0 license.
The Electric dependency has separate Business Source terms described upstream.
The production build needs no Electric compiler activation. The development
workflow (`clojure -A:dev -X dev/-main`) may require Electric login. These commands
do not set up a shared nREPL themselves.

## One durable lead, fresh workers

The lead reads its goal, settled decisions, constraints, backlog, prior summary
and the latest 12 project notes. It selects up to two ready document tasks,
chooses Claude or Codex for each, and launches independent workers concurrently.
Workers return a Markdown artifact. The same observed native Claude lead session
reviews each result against acceptance criteria before work becomes Done.
A successful native run alone does not mean the work is accepted. Local shape and
identity checks run before the lead's semantic review.

The initial backlog is deliberately small: an operator guide and a manual
acceptance checklist for this app. Workers can produce written artifacts; they
do not edit arbitrary repositories, execute model-supplied code or publish.
Claude tools are disabled; Codex workers have read-only native permissions and
instructions to use supplied context only. Workers use fresh ephemeral turns.
Lead identity is retained through the public same-provider session resume option.
This does not require Clajent's internal managed-session implementation.

- **Wake lead now:** start a cycle when ready work exists. Duplicate wakes are rejected.
- **Active / Maintenance:** check every 15 minutes / 4 hours. The backend accepts
  other whole-minute values from 1 to 10080 through configure-lead.
- **Pause schedule:** stop future scheduled cycles; the current cycle may finish.
- **Pause lead:** prevent admission of subsequent turns. Already-started turns
  finish and are retained. An incomplete cycle then needs inspection.
- **Add document work:** supply a title and acceptance criteria. This does not
  wake a paused schedule automatically.
- **Request revision:** on a reviewed work item, explicitly return it to the backlog
  while retaining the previous artifact. It makes no model call and leaves the
  schedule paused. Wake the lead after recording any corrections in project notes.
  This cannot recover interrupted or unknown native outcomes.
- **Project notes:** saved for the next cycle with ready work, not injected into a running turn. Notes alone do not trigger a model call.
  The lead's plan and reviewed summary appear as project updates.

An empty ready backlog makes no model calls and does not consume a cycle.
This first trial permits at most three nonempty cycles, with up to two workers
per cycle. Failure, rejected artifacts, an interrupted restart or the trial limit
stops scheduling. There is no automatic retry, follow-up on rejected work, general UI
recovery/reset control, repository editing workflow, or hosted scheduler yet.
Rejected documents can be explicitly revised after inspection. Other attention
causes need separate investigation before a recovery is implemented. The clock runs only while this local server and machine are running.

## State and lifecycle

`src/lab/project_lead.clj` owns the lead workflow and schedule.
`src/lab/dashboard_state.clj` constructs the shared runtime and routes commands.
`src/electric_starter_app/main.cljc` watches that state through Electric; no
handwritten polling or API routes are needed. The old assessment lifecycle remains
in `src/lab/clajent_project.clj`.

The server owns handles. Browser closure does not cancel work. JVM shutdown stops
the scheduler, requests cancellation of owned handles and waits briefly. Restart
retains completed artifacts and native lead identity, but does not reattach to
active processes. An interrupted cycle becomes attention with no automatic replay.
Only one server process may own a state file.

State is atomically saved with private file permissions in
`electric/.local/clajent-dashboard.edn`. Artifacts are private local Markdown files
under `electric/.local/lead-artifacts/<cycle>/<task>.md`, also retained as plain
text in state. Set CLAJENT_DASHBOARD_STATE to use a different state filename;
artifact location is a runtime option. Neither provider text nor Markdown is
executed or rendered as HTML. Save failures are visible; terminal facts remain in
memory, and admission of further turns is stopped.

From a JVM REPL attached to the running server:

```clojure
(require '[lab.dashboard-state :as dashboard]
         '[lab.project-lead :as lead])
(lead/project @dashboard/!state)       ; inspect only
(lead/context @dashboard/!state)       ; exact durable context for the next wake
;; The following admits real provider calls when work is ready:
;; (dashboard/command! {:action :wake-lead})
;; Schedule configuration also authorizes future calls within the trial limit:
;; (dashboard/command! {:action :configure-lead :enabled? true :mode :active
;;                     :interval-minutes 15 :maintenance-minutes 240})
(dashboard/command! {:action :pause-lead})
```

Run deterministic checks without provider calls:

```sh
clojure -Srepro -Sdeps '{:paths ["src" "resources" "test"]}' -M -e \
 '(require (quote lab.project-lead-test) (quote lab.clajent-project-test) (quote lab.dashboard-test)) (let [r (clojure.test/run-tests (quote lab.project-lead-test) (quote lab.clajent-project-test) (quote lab.dashboard-test))] (shutdown-agents) (System/exit (if (zero? (+ (:fail r) (:error r))) 0 1)))'
```

## Earlier assessment evidence

The earlier Clajent project still exposes its two original provider assessments.
Its notes remain local and unsent; only Team dashboard notes feed the lead. The
following describes that historical experiment, before the persistent lead was
added.

### Live validation, October 12, 2026

With explicit authorization to use Clajent for this product test, the dashboard
launched one Claude and one Codex assessment concurrently. Claude completed in
23,125 ms and Codex in 77,965 ms. Both returned completed Clajent outcomes and
passed the local report checks. Both observer summaries reported zero overflow
and discarded callbacks, with no in-flight callback at closure. The UI observed
four normalized activity updates per assignment. Results and native session IDs
were saved to the private EDN state, and the installed report views and project
counts remained correct after a browser reload. No provider retry was performed.

This was a product integration test with distinct assignments, not a controlled
model comparison. Claims in reports are still subject to review. In particular,
the supplied input omitted the existing dashboard code and settled project
choices. Claude therefore raised an already-settled REPL-versus-web question,
and both providers proposed some work that the adapter already implements. A
project note records that correction. The next improvement is better project
context and proposal review before escalating model-generated attention items.
Live cancellation and server-loss recovery were not exercised in this run;
those paths retain the synthetic-test coverage described above. No persistent
manager conversation or automatic follow-up was added.

## Persistent lead trial, October 13, 2026

Clajent's public turn API was sufficient for this slice; no library changes or
internal managed-session APIs were needed. Its separate development chat remained
active. The dashboard keeps ownership of project context, scheduling and review.

The real trial used three explicit cycles and nine provider turns. Eight turns
completed and one failed. Four successful lead turns reused the same observed
native Claude session across planning, review and server restarts. Four ephemeral
workers had four distinct observed sessions: two Claude and two Codex. Observer
summaries reported zero overflow and discarded callbacks. The earlier Clajent
assessment project and its saved notes were verified unchanged.

The first cycle accepted the operator guide but rejected the Codex checklist,
which ended mid-sentence at the 12,000-character artifact limit. Independent
inspection also found the guide confused Pause schedule with Pause lead. After
recording corrections as a project note, the operator explicitly requested
revisions. The same lead used that note in its next plan. The second checklist
was accepted; the second guide was rejected for saying rejected tasks return to
Ready. They actually become Blocked until an explicit Request revision.

A final, explicitly requested guide correction stopped during planning. Native
Claude structured-output validation rejected assignment instructions of 2063 and
2015 characters against the 2000-character schema bound, then reported that its
three-turn limit was exhausted. No worker was launched by that third cycle.
The error was retained, scheduling stayed paused, and the three-cycle trial cap
was not extended. The planning prompt now targets instructions under 1000
characters and explains that workers receive the full context separately. That
prompt refinement has not been live-validated by an additional provider call.

Current result: the checklist is accepted; the guide revision remains pending;
the lead needs attention and the initial trial is exhausted. There is no automatic
retry or general reset control. The local server remains useful for inspection.
The cadence implementation supports active/maintenance intervals, but this trial
did not wait through a real scheduled wake. Empty-backlog and scheduling behavior
were checked with an injected clock in deterministic tests.

Final checks: 34 tests / 191 assertions passed, plus a production client build with
zero compiler warnings. Browser checks exercised cadence selection/pause, backlog
submission, retained artifacts, explicit revision, live state transitions and
restart persistence. Native process interruption remains covered synthetically;
no destructive live interruption test was performed. Provider-generated review
is an advisory judgment, not proof of content correctness.

The next small improvement is an explicit inspected recovery/new-trial action
and a recheck of the shortened planning contract. Keep provider execution in
Clajent and outcome workflow in this app while these boundaries are useful.


## Bounded project context and Datomic experiment, October 13, 2026

`lab.project-lead/context` now produces a deterministic project-context view with
an exact UTF-8 byte budget (20 KiB by default). The full brief, settled decisions,
constraints and implementation description are mandatory. If they cannot fit,
context construction refuses before calling a provider. The same applies when
ready work exists in state but none fits in the projected context. Optional tasks are kept
whole, including acceptance criteria; working and blocked tasks precede ready
work and recent completed work. Oversized optional entries are skipped so smaller
entries can still fit. Artifact references are included without artifact bodies.
Omission counts identify missing tasks, notes, summaries and artifact references;
absence from a partial view never means the source material does not exist.

The budget covers the serialized PROJECT CONTEXT, including its metadata. Final
worker and review prompts also add instructions, the assigned task and worker
results; this is not a whole-prompt token or byte limit. A plan may select only
ready work visible in its context and still ready in current state.

```clojure
(require '[lab.project-lead :as lead]
         '[lab.project-context :as context])
(def view (lead/context @lab.dashboard-state/!state {:max-bytes 20480}))
(:context-budget view)
(context/byte-size view)
```

The isolated Datomic experiment is optional and does not replace the EDN state
or add a database dependency to ordinary app startup. From `electric/`, use the
`:datomic-trial` alias with the input state and a NEW output directory:

```sh
clojure -Srepro -M:datomic-trial -m trial.run .local/clajent-dashboard.edn .local/datomic-trial-01
```

It copies the dashboard project's settled decisions into Datomic Local 1.0.301,
saves a bounded context as a file with hash and database basis-t, makes a clearly
labelled synthetic correction, queries both current and historical decisions,
and recovers the exact old context after clean close/reopen. It also saves the
same before/after contexts as ordinary EDN for comparison. The source state is
read-only and its checksum is checked again at the end. The synthetic correction
is never applied to the actual project. Inspect the output directory's result.edn.

For a REPL, start `clojure -Srepro -A:datomic-trial` and require
`trial.datomic-context` plus `datomic.client.api`. `open!`, `decisions`,
`decision-history`, `read-checkpoint` and `close!` expose the small experiment.
Use one owning JVM; close a database before opening it from another process.
No shared MCP/HTTP service or native Babashka embedding is implemented.

This is deliberately a decision-history experiment on one copied project. Other
context still comes from the source snapshot. The context file records the exact
view constructed, not proof that any model received or used it. Datomic and the
context file are separate stores: a failed DB transaction can leave an
unreferenced file. Crash recovery, concurrent clients and production integration
are outside this experiment. Long context bodies stay in files because Local
limits strings to 4096 characters.

Official references: [Datomic Local](https://docs.datomic.com/datomic-local.html),
[Datomic history](https://docs.datomic.com/client-tutorial/history.html).
XTDB remains an alternative: its current [Clojure API](https://docs.xtdb.com/drivers/clojure.html)
supports SQL and XTQL, in-process JVM nodes (JDK 21 plus Arrow JVM options), and
Babashka clients. Its [configuration cookbook](https://docs.xtdb.com/ops/config/clojure.html)
also documents local-disk log and storage. No XTDB installation or runtime test
was performed in this slice.

Observed result: the copied project contained five settled decisions. A synthetic
correction produced the expected assertion/retraction history; as-of recovered
the original decision and the 7,397-byte trial context survived a clean reopen.
EDN snapshots recovered the same views. The actual lead context, including the
full implementation description, is 8,705 bytes and complete for this project.
Datomic adds convenient historical queries but has not yet earned migration of
the live state. The minimal standalone spike classpath contained 54 JARs totaling
20,136,902 bytes, including Clojure; this is dependency footprint, not resident
memory or a performance benchmark. The first seed attempt failed because a lookup
reference cannot resolve a newly asserted entity in the same transaction; using
its transaction-local tempid fixed that, and the failed trial directory was kept.

Final validation: 46 dashboard tests / 273 assertions and 2 Datomic helper tests /
8 assertions passed. A separate JVM recovered the persisted checkpoint bytes and
five historical decisions. The server restarted and returned HTTP 200; the live
project state checksum remained unchanged. No additional product-agent calls ran.


## Read-only context preview, October 13, 2026

The lead project page now has a **Current project context** panel. It displays
exact serialized UTF-8 bytes against the 20 KiB budget, completeness, included
counts and omission counts. Expand the artifact references to open existing task
pages, or inspect the exact EDN context as plain text. The view comes from the same
pure context function used to construct project prompts. It is current state, not
a saved record of what a previous cycle received. Opening it never starts work.

The panel distinguishes active, attention and exhausted-trial states. Mandatory
context overflow and construction failures produce explicit status messages.
A wake with oversized mandatory context currently fails before an agent call,
pauses scheduling and still counts as a trial cycle; the preview changes none of
that admission behavior. Instructions, task details and worker results added to
final prompts remain outside this displayed project-context budget.

Validation: 51 deterministic dashboard tests / 296 assertions passed; production
Electric client compiled with zero warnings. A Due Claude review found wording
and exception-fallback issues, which were corrected and checked by the caller.
Browser verification showed 8,705 / 20,480 bytes, Complete, two tasks, five
decisions, two notes, two artifact references and one prior summary. Exact text
expanded as plain text and the checklist reference navigated to its existing
item. Partial, overflow and malformed-state paths were tested deterministically;
those fixture states were not installed in the live browser. The source/build
hashes match staging, and live state remained byte-for-byte unchanged after
restart and browser inspection. No further product-agent calls ran.

The Datomic experiment remains optional. A future context receipt should preserve
the actual constructed view using existing artifacts before adding database
history; that is proposed follow-up work, not implemented behavior here.


## Saved cycle context, October 13, 2026

New cycles now save the exact serialized PROJECT context before their first
agent call. Each file is fresh under the existing cycle artifact directory,
written with private permissions, synced and then set owner-read-only. Its
reference records version, scope, cycle ID, construction time, byte length and
SHA-256. The reference must persist before any provider starts. Each turn records
that same reference and cycle ID, including failed launch attempts. A second
cycle gets a new file while earlier turns retain their original references.
Later project notes affect later cycles only.

The provenance is `:constructed`: this is the context used to build requests,
not proof of provider delivery or comprehension. It excludes the instructions,
assigned task and worker results that surround PROJECT in complete prompts.
Existing live turns were not backfilled and still have no saved context.
The current project preview remains a separate current-state view.

To inspect a new turn from the server REPL:

```clojure
(require '[lab.context-snapshot :as snapshot]
         '[lab.project-lead :as lead]
         '[lab.dashboard-state :as state])
(when-let [ref (-> @state/!state lead/project :turns last :context-snapshot)]
  (snapshot/read-text ref))
```

`read-text` checks provenance/version, the 20 KiB limit, exact file length and
hash. Missing files or mismatches raise errors; the caller must handle them.
No browser-supplied file path or new UI reader is implemented in this chunk.

A failed reference save or a pause before the first turn can leave an unreferenced
file. Preserve it for inspection. References follow the existing last-24-turn
state window; files are not automatically garbage-collected. These are explicit
local experiment limits, not a general archival service. POSIX permissions are
required by this implementation. File syncing does not establish crash consistency
between the file, directory and EDN state; power-loss recovery was not tested.
Datomic remains optional and is not used for this feature.

Validation used fake provider handles: 55 dashboard tests / 344 assertions passed.
They cover exact Unicode bytes, fresh files, same context in plan/worker/review
requests, new notes and second cycles, restart recovery, corrupted file lengths
and hashes, failed file/reference persistence, and completed/interrupted legacy
turns. A separate Due Claude static review reported no blocking defect and
identified coverage gaps that were addressed. The idle server restarted and
returned HTTP 200; installed hashes match staging and live project data is
unchanged. No product-provider calls ran and the 3/3 cycle cap remains exhausted.


## Inspect saved turn context, October 13, 2026

Open **Recent lead and worker turns**, then **Inspect saved context** on a turn.
The server looks up its reference by project and turn ID. The browser supplies no
file path. A saved context must resolve to a regular file directly within the
recorded cycle's artifact directory and pass version/provenance, byte-limit,
exact-length and SHA-256 checks before any text is returned. Metadata returned to
the UI omits the local path. Reads happen when the control opens; close and reopen
to re-read. There is no polling, reconstruction, new command or provider call.

The display distinguishes verified content, missing files, failed verification,
unavailable references and turns with no recorded context. Existing live turns
correctly show **Not recorded**. They were not backfilled from today's state.
The rendered text is the shared PROJECT section captured before planning, not a
whole prompt. It excludes per-turn instructions, task details and worker results,
and remains labelled as constructed rather than proof of provider delivery.
Snapshot details show cycle ID and hash; the plain text pane is keyboard-scrollable.

Validation: 59 dashboard tests / 377 assertions passed; production Electric client
built with zero compiler warnings. Tests include project/turn lookup, invalid
metadata, wrong-cycle references, outside-root files and symlinks, missing files,
size/hash failure and legacy turns. An isolated browser fixture on port 4315
verified available, mismatch, missing and not-recorded views. Script-shaped text
rendered literally with zero child elements inside the text pane. Fixture provider
execution and scheduling were disabled; its server and temporary tab were stopped
after verification. The installed live browser showed Not recorded on the prior
failed lead turn. Source/build hashes match staging; live project state remained
byte-for-byte unchanged. No product-provider calls ran.

A Due Claude static review informed accessibility, disclosure and cycle-directory
checks. The local filesystem is trusted against hostile concurrent mutations;
canonical-path checking and later file opening are not a general adversarial
filesystem sandbox. Blocking I/O stays capped at 20 KiB and runs only on demand.
No Datomic operational integration was added.


## Project lead attention, October 13, 2026

`lab.attention/entries` is a read-only projection of existing work-item attention
plus at most one lead notice. An inactive lead in attention gets an inspection
notice; an otherwise idle lead with an exhausted positive cycle limit and unfinished
backlog gets a trial-limit notice. Active leads, healthy manual pauses and completed
backlogs do not create a cap notice. Existing item identity and routes are retained.
A lead notice and independent task issues count separately.

Overview, project, cards, tabs and header use the same entries. The live dashboard
now shows one item needing the user, and the whole workspace shows two. Inspect lead
opens `#/p/<project-id>/lead`; the heading receives keyboard focus after rendering
and clears the sticky header. Repeated navigation within the project also focuses
the controls. This does not change any task, command, cap, schedule or provider call.

Validation: 63 tests / 407 assertions passed; production build completed with zero
compiler warnings. The installed browser verified counts, overview-to-lead focus
and same-project focus. Source/client hashes match staging and live project state
remains byte-for-byte unchanged. Both independent Due reviewers found the initial
focus-before-navigation issue; caller corrected and verified it. The sanitized
comparison is https://github.com/joshrotenberg/due/issues/37. No product-agent calls
ran; the original trial stays paused at 3/3 cycles. Datomic remains optional.


## Recovery inspection, October 13, 2026

The final failed planning turn preserved its native session identity. Bounded
inspection of the native record found three StructuredOutput submissions whose
assignment instructions were 2100, 2063 and 2015 characters. Each exceeded the
2000-character schema limit. The invocation then hit its three-turn limit, before
any worker was admitted. This is evidence of repeated output-length rejection,
not proof of context bloat, lost continuity or a Clajent failure. The currently
installed prompt already asks for under 1000 characters and tells the lead that
workers receive PROJECT directly; the failed request lacked that wording. No new
live trial has verified the change. Old turns have no saved PROJECT receipts.

See `proposals/2026-10-13-recovery/proposal.edn` and its separate
`operator-guide-candidate.md`. The candidate replaces exactly one incorrect
review-outcome sentence. It is neither promoted nor marked accepted, and does
not refresh the guide for all later dashboard features. The original artifact,
accepted checklist, failed evidence and 3/3 accounting stay unchanged.

The recommendation is to finish that correction locally. An optional isolated
one-cycle cross-provider trial is specified only as a proposal, with at most
three Clajent invocations and no schedule or retries. Its harness is not built
and execution is not authorized. The proposed independent Due review did not
launch because host automatic approval rejected transmitting the proposal.
Caller evidence checks passed; no independent review or new provider result is
claimed. No app source changed and unchanged tests/builds were not repeated.


## Authorized recovery review, October 13, 2026

The user authorized task-related transmission to Claude, resolving the host
approval blocker. The saved proposal was reviewed through Due with tools disabled.
Its answer contract passed caller validation. This was a facts-only review, not
an independent inspection of source, artifacts or native evidence. The recommendation
to correct the guide locally stands. The optional proposal now pins inputs, names
existing interfaces, distinguishes caller-constructed PROJECT receipts from provider
delivery, specifies execution/output limits, and requires exact candidate comparison
in addition to lead acceptance. See the proposal and adjacent review JSON.

No product trial ran, no cap was expanded and no artifact was promoted. The original
3/3 state is unchanged. The isolated harness still requires implementation and a
deterministic rehearsal if that experiment is selected. The prior rejection record
is retained under `before-authorized-review/`; it is historical, not a current blocker.


## Local guide completed, October 13, 2026

The selected local correction is published in [OPERATOR-GUIDE.md](OPERATOR-GUIDE.md).
It differs from the retained agent guide in exactly one sentence, correcting the
Blocked, Request revision and Wake behavior. It is not a refresh for all later
dashboard features. The original agent artifact and review remain as trial evidence;
this document does not change their acceptance state. The accepted checklist and
exhausted 3/3 trial remain untouched. No provider calls ran for this closeout.

The user selected this finish instead of another agent experiment. No isolated
harness or new trial is queued. Provenance and hashes are saved in
`proposals/2026-10-13-recovery/local-correction-receipt.edn`.


## Next direction: develop the tool through itself

The user chose to keep frontend and library under the Clajent project directory
initially. `plans/self-development.edn` records the proposed layout and readiness
gates. The library stays at the root; Electric belongs in `apps/dashboard` with its
own dependencies. Relocation has not yet happened. The next implementation chunk
is deterministic colocation, preserving the old demo and evidence.

The first self-development loop is one isolated code worker, caller-run checks tied
to its exact diff, another-provider review, and explicit operator acceptance. A
frontend change followed by a library change through that loop proves the useful
starting point. Existing one-shot Clajent APIs suffice; managed-session parity,
Datomic integration and automatic self-deployment are not prerequisites. The running
manager remains on a known-good checkout, separate from code candidates. This new
direction does not restart the exhausted document trial or authorize live code work.
