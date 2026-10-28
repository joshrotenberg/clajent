---
name: review-pr
description: Review one GitHub pull request with Claude or Codex and print findings as EDN. Read-only; posts nothing.
---

# review-pr

```sh
cj run review-pr NUMBER [--provider claude|codex] [--repo OWNER/REPO] [--focus TEXT] [--model MODEL]
```

Run from a checkout of the repository. The skill:

1. Reads the PR (title, body, branches, size) and its checks with `gh`.
2. Reads the diff with `gh pr diff` (truncated at 200,000 characters).
3. Runs one turn in the current directory with read-only tools: Claude gets
   `Read`, `Grep` and `Glob` with `dontAsk`; Codex gets the `read-only` sandbox
   with `never` approval.
4. Asks for structured output and prints:

```clojure
{:pr 42 :title "..." :checks {:state :pass :counts {...}}
 :status :completed            ; provider status, not a judgment of the review
 :review {"verdict" "approve|comment|request-changes"
          "summary" "..."
          "findings" [{"severity" "high|medium|low" "file" "..." "line" 10 "summary" "..."}]}
 :usage {...} :cost-usd 0.12}
```

The review is provider output. Check findings against the code before acting
on them. Nothing is posted to GitHub; to comment, use `gh pr review` yourself.
