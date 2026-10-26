# Regressions before product repair

Both BB/JVM run35tests/226assertions with7failures/0errors through saved public
run/task/process checks. The failures cover preflight parser admission, summary
idempotence/non-text loss and the stack-failure injection. The BB injection failure
was later identified as a native-image constructor limitation, not a codec defect.
All failed output, source patch, command/process identities and history remain.
