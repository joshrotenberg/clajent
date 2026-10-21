# Parked application work

Josh's October 20 direction keeps main focused on the portable library. Tracked
apps and their root build/serve aliases are removed from main, with complete
committed snapshots preserved separately:

| Ref | Revision | Contents |
| --- | --- | --- |
| `apps-paused` | `1456e8c156b3178a187694ca5f0f758fb5314457` | Later dashboard checkpoint `8709edb` merged with current library main `bf50bc1`; app tree exactly matches the dashboard checkpoint. |
| `apps-main-snapshot` | `bf50bc108bd6204d8a1b186f6be17e14898e6b82` | Exact main before app removal, including retained-turn-events PR #1. |
| `apps-paused-recent-work` | `5bea87613e7dc1271d635fec503e454dfa0b8ca3` | Preserved, **unaccepted** Recent Work candidate; known rendering defect, never promoted by this change. |

The later app tree is `6196ff0a910d257e61224ca870ee3d5f4a926ab5`; main's previous
app tree is `62798f1eba66743b00d8f55595d30ab9eaedfd92`. A saved Clajent workflow
verified the preserved refs/tree identities before removing 71 tracked app files.
Root `src`, `test`, `examples` and `deps.edn` are unchanged by app isolation.
A follow-up Clajent check resolves the later dashboard checkpoint and all three
backup refs against the documented exact commits, including the unaccepted candidate.

To resume later, create an owned worktree from `origin/apps-paused` and read its
`apps/dashboard/work-log.edn`, operator guide and code-work documents. Inspect
the separate unaccepted candidate only as evidence; do not merge it blindly.
Its populated Recent Work view also displays the empty-state text. The proposed
parenthesis correction still needs a fresh build/browser check and review.

Existing primary/dashboard/trial checkouts under Documents were not switched,
cleaned or deleted. Their untracked files, ignored state, original candidate refs,
exhausted document trial and any runtime remain untouched. The app branches hold
committed code and records, not raw provider/state backups; those stay where they
were locally. Do not restart a server or replay a trial merely to inspect a branch.

The old shared repository has malformed duplicate refs that prevent its normal
fetch. Integration uses the clean `clajent-mainline` clone instead. Local import
of the one explicit candidate ref succeeded without repairing or deleting old
refs. Unrelated old paused automations remain paused.
