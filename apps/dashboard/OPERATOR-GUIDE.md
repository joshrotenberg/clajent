# Dashboard Operator Guide

This guide covers the existing Electric dashboard for one project lead. A separate section lists features that are not implemented.

## Starting the server

Run `bb serve` from the `cljs-demos` directory to start the built servers. The local server must be running for any lead or worker activity, including scheduled cycles. There is no hosted scheduler.

## Navigation

- **Overview**: the entry point listing projects.
- **Project**: `http://127.0.0.1:4313/#/p/dashboard`. Shows the backlog, project notes, lead replies and the project controls.
- **Task detail**: shows the task's artifact as plain-text Markdown, its acceptance criteria and the lead's review rationale.

## Project controls

- **Wake lead**: asks the lead to run a cycle now. The server deduplicates starts, so pressing Wake while a cycle is already starting or running does not start a second one.
- **Active (15m)**: schedules a cycle every 15 minutes.
- **Maintenance (4h)**: schedules a cycle every 240 minutes.
- **Pause schedule**: stops future scheduled cycles. It does not stop later worker or review turns in the cycle that is already running.
- **Pause lead**: blocks any new turns from starting. Turns that have already started finish, and their results are kept. A cycle left incomplete this way needs inspection.

If the backlog is empty, a cycle makes no model calls.

## Adding document tasks

Add a task with a title and acceptance criteria. Tasks in this trial produce written deliverables only. The lead picks tasks that are ready.

## Notes and lead replies

Project notes are added at the lead's next wake. They are not inserted into a turn that is already running. The lead replies after it reviews the work.

## Workers and review

- The lead keeps its context and its own session between cycles.
- Each worker turn starts fresh, has a fixed scope and is never resumed.
- The lead reviews each worker artifact before marking a task done. A task that fails review becomes Blocked and scheduling pauses. After inspecting the result, use Request revision to return it to Ready; a separate Wake is required, and existing attention and trial-limit guards still apply.
- Worker suggestions are not human decisions. They do not change project decisions on their own.

## Request revision

Request revision is available for reviewed written tasks after you have inspected them. It:

- returns the task to Ready,
- keeps the old artifacts,
- makes no model call,
- never wakes the lead.

You need to press Wake separately for the lead to pick the task up again. Request revision cannot reset interrupted or unknown runs.

## Failure, interruption and restart

- A failed cycle pauses scheduling. There is no automatic retry.
- Failed, attention or unknown cycles cannot be resumed by pressing Wake or by turning on a cadence. Inspect them separately.
- A server restart keeps completed work and the lead session. A cycle interrupted by a restart pauses with an unknown outcome and is not replayed automatically.
- Running sessions are not reattached after a restart.

## Local persistence

- Dashboard state: `electric/.local/clajent-dashboard.edn`
- Artifacts: `electric/.local/lead-artifacts`

## REPL access

The browser has no REPL console. You can use the server namespaces from a JVM REPL attached to the server.

## Trial limits

- At most two workers per cycle.
- Three cycles in this trial.
- Written documents only. Tasks do not edit repositories or run code from model output.

## Not implemented

- Hosted scheduler
- Automatic retries
- Repository edits
- Reattaching to running sessions
- Browser REPL console
