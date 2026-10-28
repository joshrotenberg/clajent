---
name: work-issue
description: Work one GitHub issue with Claude or Codex on a new local branch, then print the changes as EDN. Does not commit, push or open a PR.
---

# work-issue

```sh
cj run work-issue NUMBER [--provider claude|codex] [--repo OWNER/REPO] [--branch NAME] [--model MODEL]
```

Run from a clean checkout of the repository. The skill:

1. Reads the issue with `gh`.
2. Creates and switches to a branch (default `issue-NUMBER-title-slug`) from
   the current HEAD. It refuses to start on a dirty worktree.
3. Runs one turn in the checkout that may edit files and run commands. Claude
   gets `acceptEdits` with `Bash` allowed, so it can run builds and tests
   without prompts. Codex gets the `workspace-write` sandbox with `never` approval.
4. Prints the outcome:

```clojure
{:issue 17 :title "..." :branch "issue-17-..."
 :status :completed             ; provider status, not acceptance
 :summary "provider's final message"
 :changes {...}                 ; clajent.git/status of the worktree
 :diff-stat [...]               ; against the starting HEAD
 :usage {...} :cost-usd 0.85}
```

When the turn completes, new files are marked with `git add --intent-to-add`
so they appear in `:diff-stat`; their content is not staged.

Review the diff and run the checks yourself before committing. The skill leaves
everything uncommitted on the branch so you decide what to keep.
