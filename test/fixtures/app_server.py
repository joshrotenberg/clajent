#!/usr/bin/env python3
"""Synthetic stdio peer: invented envelopes, no provider calls or tools."""
import json
import os
import pathlib
import sys
import time

config = json.loads(pathlib.Path("fixture.json").read_text())
mode = config.get("mode", "normal")
pathlib.Path("pid").write_text(str(os.getpid()))
if config.get("record_context"):
    # The environment and, when set, the CODEX_HOME the owner generated.
    home = {}
    if os.environ.get("CODEX_HOME"):
        for entry in sorted(pathlib.Path(os.environ["CODEX_HOME"]).iterdir()):
            home[entry.name] = ({"link": os.readlink(entry)} if entry.is_symlink()
                                else {"text": entry.read_text()})
    pathlib.Path("context.json").write_text(json.dumps({"argv": sys.argv[1:], "env": dict(os.environ),
                                                        "codex_home": home}))
if mode == "broken-stdin":
    os.close(0)
    pathlib.Path("ready").touch()
    while True:
        time.sleep(0.01)

def emit(frame):
    print(json.dumps(frame), flush=True)

initialized = False
thread_count = 0
turn_count = 0
control_count = 0
active = None
delayed_controls = []
approval_response_count = 0
queue_count = 0
queue_list_count = 0
queue_delete_count = 0
queue_update_count = 0
queue_reorder_count = 0
queued_submissions = {}

def finish_active(status=None):
    global active
    if active is None:
        return
    status = status or ("interrupted" if active.get("interrupt_requested") else "completed")
    tid, turn_id = active["threadId"], active["id"]
    if status == "completed":
        emit({"method": "item/completed", "params": {"threadId": tid, "turnId": turn_id,
              "item": {"type": "agentMessage", "id": "answer", "phase": "final_answer",
                       "text": active.get("text", "Controlled fixture answer")}}})
    emit({"method": "turn/completed", "params": {"threadId": tid,
          "turn": {"id": turn_id, "status": status, "items": []}}})
    active = None

for line in sys.stdin:
    frame = json.loads(line)
    with open("seen.jsonl", "a") as seen:
        seen.write(json.dumps(frame) + "\n")
    if "method" not in frame:
        approval_response_count += 1
        pathlib.Path("approval-response-" + str(approval_response_count)).touch()
        if config.get("approval_eof", False):
            sys.exit(0)
        if not config.get("quiet_responses", False):
            emit({"method": "fixture/approval_received", "params": frame})
        if active is not None and active.get("responses_left") is not None:
            active["responses_left"] -= 1
            if active["responses_left"] == 0:
                finish_active()
        continue
    method = frame["method"]
    if method == "initialize":
        if mode == "init-error":
            emit({"id": frame["id"], "error": {"code": -32600, "message": "synthetic refusal", "data": None}})
            continue
        if mode == "hang-init":
            while True:
                time.sleep(0.01)
        emit({"method": "future/interleaved", "params": {"kept": True}, "extra": 1})
        for n in range(config.get("init_flood", 0)):
            emit({"method": "fixture/flood", "params": n})
        emit({"id": frame["id"], "result": {"codexHome": "/synthetic/codex",
             "platformFamily": "unix", "platformOs": "fixture", "userAgent": "synthetic/1"}})
    elif method == "initialized":
        initialized = True
        pathlib.Path("ready").touch()
        emit({"method": "fixture/ready", "params": None})
    elif not initialized:
        emit({"id": frame["id"], "error": {"code": -32600, "message": "Not initialized"}})
    elif method == "thread/start":
        cases = config.get("thread_cases", [{}])
        case = cases[min(thread_count, len(cases) - 1)]
        thread_count += 1
        thread = {"id": case.get("id", "019b1e96-6935-7a02-a61e-325504b0b832"),
                  "cwd": frame.get("params", {}).get("cwd", os.getcwd()), "ephemeral": True,
                  "turns": [], "status": {"type": "idle"}, "extra": {"kept": True}}
        # Unrelated notifications cannot supply an RPC request's identity.
        emit({"method": "thread/started", "params": {"thread": {"id": "019b1e96-6935-7a02-a61e-325504b0b833"}}})
        for n in range(config.get("thread_flood", 0)):
            emit({"method": "fixture/flood", "params": n})
        if case.get("mode") == "hang":
            while True:
                time.sleep(0.01)
        elif case.get("mode") == "eof":
            sys.exit(0)
        elif case.get("mode") == "rpc-error":
            emit({"id": frame["id"], "error": {"code": -32001, "message": "synthetic thread rejection", "data": None}})
        else:
            if case.get("mode") == "missing-id":
                del thread["id"]
            result = {"thread": thread, "model": "effective-fixture-model", "modelProvider": "fixture-provider",
                      "cwd": thread["cwd"], "approvalPolicy": "never", "approvalsReviewer": "user",
                      "sandbox": {"type": "readOnly"}, "extra": {"kept": True}}
            emit({"method": "thread/started", "params": {"thread": thread}})
            emit({"id": frame["id"], "result": result})
    elif method == "thread/queue/add":
        cases = config.get("queue_cases", [{}])
        case = cases[min(queue_count, len(cases) - 1)]
        queue_count += 1
        if case.get("mode") == "eof":
            sys.exit(0)
        if case.get("mode") == "delayed":
            pathlib.Path("queue-waiting").touch()
            while not pathlib.Path("queue-release").exists():
                time.sleep(0.01)
        if case.get("mode") == "rpc-error":
            emit({"id": frame["id"], "error": {"code": -32001, "message": "synthetic queue rejection",
                  "data": {"kept": True}}})
            continue
        submission = {"id": "queue-" + str(queue_count),
                      "clientUserMessageId": frame["params"]["clientUserMessageId"],
                      "input": frame["params"]["input"], "extra": {"kept": True}}
        submission.update(case.get("submission", {}))
        queued_submissions.setdefault(frame["params"]["threadId"], []).append(submission)
        result = case.get("reply", {"queuedSubmission": submission, "extra": {"kept": True}})
        emit({"method": "thread/queue/changed", "params": {"threadId": frame["params"]["threadId"]}})
        emit({"id": frame["id"], "result": result})
        if case.get("mode") in ["auto-complete", "auto-missing-start", "auto-wrong-thread"]:
            tid = frame["params"]["threadId"]
            queued_submissions[tid] = []
            observed_tid = "019b1e96-6935-7a02-a61e-325504b0b833" if case.get("mode") == "auto-wrong-thread" else tid
            if case.get("mode") != "auto-missing-start":
                emit({"method": "turn/started", "params": {"threadId": observed_tid,
                      "turn": {"id": "automatic-1", "status": "inProgress", "items": []}}})
            emit({"method": "item/completed", "params": {"threadId": observed_tid, "turnId": "automatic-1",
                  "item": {"type": "agentMessage", "id": "auto-answer", "phase": "final_answer", "text": case.get("text", "auto")}}})
            emit({"method": "turn/completed", "params": {"threadId": observed_tid,
                  "turn": {"id": "automatic-1", "status": "completed", "items": []}}})
    elif method == "thread/queue/list":
        cases = config.get("queue_list_cases", [{}])
        case = cases[min(queue_list_count, len(cases) - 1)]
        queue_list_count += 1
        if case.get("mode") == "eof":
            sys.exit(0)
        if case.get("mode") == "delayed":
            pathlib.Path("queue-list-waiting").touch()
            while not pathlib.Path("queue-list-release").exists():
                time.sleep(0.01)
        emit({"method": "thread/queue/changed", "params": {"threadId": "019b1e96-6935-7a02-a61e-325504b0b833"}})
        emit({"method": "thread/queue/changed", "params": {"threadId": frame["params"]["threadId"]}})
        if case.get("mode") == "rpc-error":
            emit({"id": frame["id"], "error": {"code": -32001, "message": "synthetic list rejection",
                  "data": {"kept": True}}})
        else:
            emit({"id": frame["id"], "result": case.get("reply", {"data": queued_submissions.get(frame["params"]["threadId"], []),
                  "nextCursor": None, "extra": {"kept": True}})})
    elif method == "thread/queue/reorder":
        cases = config.get("queue_reorder_cases", [{}])
        case = cases[min(queue_reorder_count, len(cases) - 1)]
        queue_reorder_count += 1
        if case.get("mode") == "eof":
            sys.exit(0)
        if case.get("mode") == "delayed":
            pathlib.Path("queue-reorder-waiting").touch()
            while not pathlib.Path("queue-reorder-release").exists():
                time.sleep(0.01)
        tid = frame["params"]["threadId"]
        ids = frame["params"]["queuedSubmissionIds"]
        previous = queued_submissions.get(tid, [])
        by_id = {q["id"]: q for q in previous}
        # Fixture-only complete-permutation rule; no native constraint is inferred.
        if case.get("mode") == "rpc-error" or len(ids) != len(set(ids)) or set(ids) != set(by_id):
            emit({"id": frame["id"], "error": {"code": -32001, "message": "synthetic reorder rejection",
                  "data": {"kept": True}}})
            continue
        queued_submissions[tid] = [by_id[qid] for qid in ids]
        emit({"method": "thread/queue/changed", "params": {"threadId": "019b1e96-6935-7a02-a61e-325504b0b833"}})
        emit({"method": "thread/queue/changed", "params": {"threadId": tid}})
        emit({"id": frame["id"], "result": case.get("reply", {})})
    elif method == "thread/queue/update":
        cases = config.get("queue_update_cases", [{}])
        case = cases[min(queue_update_count, len(cases) - 1)]
        queue_update_count += 1
        if case.get("mode") == "eof":
            sys.exit(0)
        if case.get("mode") == "delayed":
            pathlib.Path("queue-update-waiting").touch()
            while not pathlib.Path("queue-update-release").exists():
                time.sleep(0.01)
        tid = frame["params"]["threadId"]
        target = frame["params"]["queuedSubmissionId"]
        selected = next((q for q in queued_submissions.get(tid, []) if q["id"] == target), None)
        if case.get("mode") == "rpc-error" or selected is None:
            emit({"id": frame["id"], "error": {"code": -32001, "message": "synthetic update rejection",
                  "data": {"kept": True}}})
            continue
        selected["input"] = frame["params"]["input"]
        submission = dict(selected)
        submission.update(case.get("submission", {}))
        emit({"method": "thread/queue/changed", "params": {"threadId": "019b1e96-6935-7a02-a61e-325504b0b833"}})
        emit({"method": "thread/queue/changed", "params": {"threadId": tid}})
        emit({"id": frame["id"], "result": case.get("reply", {"queuedSubmission": submission,
              "extra": {"kept": True}})})
    elif method == "thread/queue/delete":
        cases = config.get("queue_delete_cases", [{}])
        case = cases[min(queue_delete_count, len(cases) - 1)]
        queue_delete_count += 1
        if case.get("mode") == "eof":
            sys.exit(0)
        if case.get("mode") == "delayed":
            pathlib.Path("queue-delete-waiting").touch()
            while not pathlib.Path("queue-delete-release").exists():
                time.sleep(0.01)
        if case.get("mode") == "rpc-error":
            emit({"id": frame["id"], "error": {"code": -32001, "message": "synthetic delete rejection",
                  "data": {"kept": True}}})
            continue
        tid = frame["params"]["threadId"]
        target = frame["params"]["queuedSubmissionId"]
        previous = queued_submissions.get(tid, [])
        remaining = [q for q in previous if q["id"] != target]
        queued_submissions[tid] = remaining
        emit({"method": "thread/queue/changed", "params": {"threadId": "019b1e96-6935-7a02-a61e-325504b0b833"}})
        emit({"method": "thread/queue/changed", "params": {"threadId": tid}})
        emit({"id": frame["id"], "result": case.get("reply", {"deleted": len(previous) != len(remaining),
              "extra": {"kept": True}})})
    elif method in ["turn/start", "thread/queue/start"]:
        if method == "thread/queue/start":
            tid = frame["params"]["threadId"]
            pending = queued_submissions.get(tid, [])
            target = frame["params"].get("queuedSubmissionId")
            selected = next((q for q in pending if target is None or q["id"] == target), None)
            if selected is None:
                emit({"id": frame["id"], "error": {"code": -32002, "message": "synthetic selection missing"}})
                continue
            queued_submissions[tid] = [q for q in pending if q["id"] != selected["id"]]
            emit({"method": "thread/queue/changed", "params": {"threadId": tid}})
        cases = config.get("turn_cases", [{}])
        case = cases[min(turn_count, len(cases) - 1)]
        turn_count += 1
        tid = frame["params"]["threadId"]
        turn_id = case.get("id", "turn-" + str(turn_count))
        def event(method, params):
            emit({"method": method, "params": params})
        def automatic_tail():
            opts = case.get("auto_tail", {})
            if not queued_submissions.get(tid):
                return
            if not opts.get("leave_queue", False):
                queued_submissions[tid].pop(0)
            tail_tid = "019b1e96-6935-7a02-a61e-325504b0b833" if opts.get("wrong_thread", False) else tid
            if not opts.get("omit_start", False):
                event("turn/started", {"threadId": tail_tid,
                      "turn": {"id": "automatic-tail", "status": "inProgress", "items": []}})
            event("item/completed", {"threadId": tail_tid, "turnId": "automatic-tail",
                  "item": {"type": "agentMessage", "id": "tail-answer", "phase": "final_answer", "text": opts.get("text", "tail")}})
            event("turn/completed", {"threadId": tail_tid,
                  "turn": {"id": "automatic-tail", "status": opts.get("status", "completed"), "items": []}})
            if opts.get("extra_turn", False):
                event("turn/started", {"threadId": tid,
                      "turn": {"id": "unexpected-extra", "status": "inProgress", "items": []}})
        def item(text, phase, item_id="answer"):
            event("item/completed", {"threadId": tid, "turnId": turn_id, "completedAtMs": 1,
                  "item": {"type": "agentMessage", "id": item_id, "text": text, "phase": phase}})
        event("turn/completed", {"threadId": "019b1e96-6935-7a02-a61e-325504b0b833",
              "turn": {"id": turn_id, "status": "completed", "items": []}})
        event("turn/completed", {"threadId": tid,
              "turn": {"id": "other-turn", "status": "completed", "items": []}})
        if case.get("mode") == "rpc-error":
            emit({"id": frame["id"], "error": {"code": -32001, "message": "synthetic turn rejection"}})
            continue
        if case.get("mode") == "preack-eof":
            sys.exit(0)
        if case.get("mode") == "preack-flood":
            for n in range(70):
                event("fixture/early", {"n": n})
                time.sleep(0.005)
        # Events deliberately precede the matching RPC start reply.
        item("Narration is not the answer", "commentary", "narration")
        event("item/agentMessage/delta", {"threadId": tid, "turnId": turn_id, "itemId": "answer", "delta": "Part "})
        event("item/agentMessage/delta", {"threadId": tid, "turnId": turn_id, "itemId": "answer", "delta": "two"})
        if case.get("mode") == "preack-gated":
            pathlib.Path("before-turn-ack").touch()
            while not pathlib.Path("start-release").exists():
                time.sleep(0.01)
        if case.get("mode") == "terminal-before-ack":
            item("Early queued answer", "final_answer")
            event("turn/completed", {"threadId": tid,
                  "turn": {"id": turn_id, "status": "completed", "items": []}})
        if case.get("auto_tail", {}).get("before_ack", False):
            item(case.get("text", "Final fixture answer"), "final_answer")
            event("turn/completed", {"threadId": tid,
                  "turn": {"id": turn_id, "status": "completed", "items": []}})
            automatic_tail()
            emit({"id": frame["id"], "result": {"turn": {"id": turn_id, "status": "inProgress", "items": []}}})
            continue
        started_turn = {"id": turn_id, "status": "inProgress", "items": []}
        if "root_turn_id" in case:
            started_turn["rootTurnId"] = case["root_turn_id"]
        emit({"id": frame["id"], "result": {"turn": started_turn}})
        if case.get("mode") == "terminal-before-ack":
            continue
        if case.get("mode") == "controlled":
            active = {"threadId": tid, "id": turn_id, "text": case.get("text", "Controlled fixture answer")}
            active["responses_left"] = case.get("complete_after_responses")
            for n, request in enumerate(case.get("approvals", [])):
                params = {"threadId": tid, "turnId": turn_id, "itemId": "command-item",
                          "startedAtMs": 1, "command": None, "approvalId": "callback-id",
                          "extra": {"kept": True}}
                params.update(request.get("params", {}))
                if request.get("omit_item", False):
                    del params["itemId"]
                emit({"id": request.get("id", "approval-" + str(turn_count) + "-" + str(n)),
                      "method": request.get("method", "item/commandExecution/requestApproval"), "params": params})
                time.sleep(0.005)
            continue
        if case.get("mode") == "side-flood":
            for n in range(70):
                event("fixture/unrelated", {"n": n})
                time.sleep(0.005)
        if case.get("mode") == "eof":
            sys.exit(0)
        if case.get("mode") == "gated":
            pathlib.Path("turn-ready").touch()
            while not pathlib.Path("turn-release").exists():
                time.sleep(0.01)
            pathlib.Path("turn-release").unlink()
        if "action_type" in case:
            event("item/started", {"threadId": tid, "turnId": turn_id,
                  "item": {"type": case["action_type"], "id": "unexpected-action"}})
        for n in range(case.get("delta_flood", 0)):
            event("item/agentMessage/delta", {"threadId": tid, "turnId": turn_id, "itemId": "answer", "delta": "."})
            time.sleep(0.005)
        if not case.get("omit_final", False):
            item(case.get("text", "Final fixture answer"), "final_answer")
        terminal = {"id": turn_id, "status": case.get("status", "completed"), "items": []}
        if "root_turn_id" in case:
            terminal["rootTurnId"] = case["root_turn_id"]
        if terminal["status"] == "failed":
            terminal["error"] = {"message": "synthetic turn failure"}
        event("turn/completed", {"threadId": tid, "turn": terminal})
        if case.get("post_terminal_flood"):
            # Frames that arrive after the turn's terminal, once the test releases them.
            pathlib.Path("post-terminal").touch()
            while not pathlib.Path("post-terminal-release").exists():
                time.sleep(0.01)
            pathlib.Path("post-terminal-release").unlink()
            for n in range(case["post_terminal_flood"]):
                emit({"method": "fixture/flood", "params": n})
        if "auto_tail" in case:
            automatic_tail()
    elif method in ["turn/steer", "turn/interrupt"]:
        cases = config.get("control_cases", [{}])
        case = cases[min(control_count, len(cases) - 1)]
        control_count += 1
        requested = frame["params"].get("expectedTurnId" if method == "turn/steer" else "turnId")
        if active is None or requested != active["id"] or frame["params"]["threadId"] != active["threadId"]:
            emit({"id": frame["id"], "error": {"code": -32000, "message": "no matching active turn",
                  "data": {"requested": requested}}})
            continue
        if case.get("mode") == "eof":
            sys.exit(0)
        if case.get("mode") == "rpc-error":
            emit({"id": frame["id"], "error": {"code": -32001, "message": "synthetic control rejection",
                  "data": {"kept": True}}})
            continue
        response = {"turnId": active["id"], "extra": {"kept": True}} if method == "turn/steer" else {}
        if case.get("mode") == "invalid-reply":
            response = case.get("reply", {"turnId": "wrong-turn"})
        if method == "turn/interrupt":
            active["interrupt_requested"] = True
        if case.get("mode") == "terminal-first":
            finish_active()
            delayed_controls.append({"id": frame["id"], "result": response})
        else:
            emit({"id": frame["id"], "result": response})
            if case.get("complete_after_ack", False):
                finish_active(case.get("terminal_status"))
    elif method == "fixture/complete":
        emit({"id": frame["id"], "result": {}})
        finish_active(frame.get("params", {}).get("status"))
    elif method == "fixture/emit":
        emit({"id": frame["id"], "result": {}})
        for out in frame.get("params", {}).get("frames", []):
            emit(out)
    elif method == "fixture/release-controls":
        emit({"id": frame["id"], "result": {}})
        for response in delayed_controls:
            emit(response)
        delayed_controls.clear()
    elif method == "fixture/cwd":
        emit({"id": frame["id"], "result": os.getcwd()})
    elif method == "echo":
        emit({"method": "fixture/progress", "params": {"id": frame["id"]}})
        emit({"id": frame["id"], "result": frame.get("params")})
    elif method == "echo-size":
        emit({"id": frame["id"], "result": len(line.rstrip("\n").encode("utf-8"))})
    elif method == "pause-reading":
        pathlib.Path("paused").touch()
        emit({"id": frame["id"], "result": "paused"})
        while not pathlib.Path("read-release").exists():
            time.sleep(0.01)
    elif method == "delayed-echo":
        pathlib.Path("delayed").touch()
        while not pathlib.Path("reply-release").exists():
            time.sleep(0.01)
        emit({"id": frame["id"], "result": frame.get("params")})
    elif method == "eof":
        sys.stderr.write("synthetic EOF diagnostic\n")
        sys.stderr.flush()
        sys.exit(0)
    elif method == "malformed":
        print("{invalid json", flush=True)
        while True:
            time.sleep(0.01)
    elif method == "flood":
        for n in range(100):
            emit({"method": "fixture/flood", "params": n})
        while True:
            time.sleep(0.01)
    elif method == "burst":
        for n in range(frame.get("params", {}).get("count", 1)):
            emit({"method": "fixture/flood", "params": n})
        emit({"id": frame["id"], "result": {}})
    elif method == "approval":
        for n in range(frame.get("params", {}).get("count", 1)):
            emit({"id": "approval-" + str(n + 1), "method": "item/commandExecution/requestApproval", "params": {}})
        emit({"id": frame["id"], "result": "request exposed; no automatic answer"})
    elif method == "pending":
        pass
    else:
        emit({"id": frame["id"], "error": {"code": -32601, "message": "Unknown method"}})
