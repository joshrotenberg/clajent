# Caller fixture used an unavailable Babashka self-PID API

The write child failed compilation on ProcessHandle/current before any synthetic
scheduler/handler/checkpoint effects. The process result is failed/nonzero, not a
restart proof. Raw stderr, child receipt, exact fixture/workflow/inputs, actual
runtime-rendered skills/hash pins, source snapshot and terminal history remain.
The parent already owns native child PID/start/exit evidence from clajent.proc;
use those receipts to distinguish processes instead of requiring a child self-PID
API. This is caller fixture portability friction, not a scheduler/library defect.
The read phase did not run. Start a fresh attempt after the fixture correction;
no original controller/provider/app was touched or replayed.
