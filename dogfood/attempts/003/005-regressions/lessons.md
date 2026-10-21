# Preserve the failing implementation before repair

The focused BB suite ran through the saved Clajent workflow against the original
implementation with new regression tests. It recorded 16 tests / 91 assertions,
five failures and zero errors: index contents changed during status, global/local
display settings hid untracked paths and rename identity, and a pr-checks error
lacked canonical cwd and parsed body. The root is failed/checks-failed and was
published/read back through history. This is the expected pre-fix reproduction,
not a passing candidate. The raw byte-array assertion and outputs remain local.

The subsequent source repair is separate. The existing 002 receipts and original
review remain unchanged. A failed command does not erase evidence or authorize
an automatic mutation retry. Tests use temporary Git repositories and synthetic
gh only; this attempt's real GitHub metadata queries were read-only.
