#!/usr/bin/env python3
"""Synthetic Claude-shaped duplex peer; no provider/model/tool calls."""
import json
import os
import pathlib
import signal
import sys
import time
import threading

# Python keeps SIGINT ignored when the parent ignored it (a suite started from a
# backgrounded shell job); install the default handler so SIGINT always raises
# KeyboardInterrupt, as it does for an interactive parent.
signal.signal(signal.SIGINT, signal.default_int_handler)
config = json.loads(pathlib.Path("fixture.json").read_text())
turn_count = 0
previous_result = None
active = None
delayed_controls = []
control_count = 0
permission_response_count = 0
peer_lock = threading.RLock()
emit_lock = threading.Lock()
pathlib.Path("pid").write_text(str(os.getpid()))
pathlib.Path("argv.json").write_text(json.dumps(sys.argv[1:]))
pathlib.Path("cwd.txt").write_text(str(pathlib.Path.cwd()))
if config.get("record_context"):
    # The environment, when set the CODEX_HOME the owner generated, and the
    # appended prompt file.
    home = {}
    if os.environ.get("CODEX_HOME"):
        for entry in sorted(pathlib.Path(os.environ["CODEX_HOME"]).iterdir()):
            home[entry.name] = ({"link": os.readlink(entry)} if entry.is_symlink()
                                else {"text": entry.read_text()})
    prompt_file = None
    if "--append-system-prompt-file" in sys.argv:
        path = sys.argv[sys.argv.index("--append-system-prompt-file") + 1]
        prompt_file = {"path": path, "text": pathlib.Path(path).read_text()}
    pathlib.Path("context.json").write_text(json.dumps({"argv": sys.argv[1:], "env": dict(os.environ),
                                                        "codex_home": home, "prompt_file": prompt_file}))
if config.get("mode") == "broken-stdin":
    os.close(0)
    pathlib.Path("ready").touch()
    while True:
        time.sleep(0.01)

def emit(frame):
    with emit_lock:
        sys.stdout.write(json.dumps(frame) + "\n")
        sys.stdout.flush()

def finish_active():
    global active, previous_result
    if active is None:
        return
    interrupted = active.get("interrupt_requested", False)
    result = {"type": "result", "session_id": active["session_id"],
              "uuid": "terminal-" + str(active["index"]),
              "subtype": "error_during_execution" if interrupted else "success",
              "is_error": interrupted,
              "result": "synthetic interrupted" if interrupted else "Controlled final answer"}
    result.update(config.get("controlled_terminal", {}))
    if interrupted:
        result["errors"] = ["synthetic interruption"]
    previous_result = result
    emit(result)
    active = None

def gates():
    while True:
        with peer_lock:
            if active is not None and pathlib.Path("finish-turn").exists():
                pathlib.Path("finish-turn").unlink()
                finish_active()
            if delayed_controls and pathlib.Path("release-ack").exists():
                pathlib.Path("release-ack").unlink()
                for response in delayed_controls:
                    emit(response)
                delayed_controls.clear()
        time.sleep(0.01)

threading.Thread(target=gates, daemon=True).start()

if config.get("stderr_text"):
    sys.stderr.write(config["stderr_text"])
    sys.stderr.flush()

if not config.get("omit_init", False):
    init = {"type": "system", "subtype": "init", "session_id": config.get("session", "synthetic-session")}
    for key in ["model", "permissionMode", "claude_code_version"]:
        if key in config.get("init_metadata", {}):
            init[key] = config["init_metadata"][key]
    emit(init)
emit({"type": "future_event", "extra": {"kept": True}})
if "--permission-prompt-tool" in sys.argv:
    emit({"type": "control_request", "request_id": "permission-1",
          "request": {"subtype": "can_use_tool", "tool_name": "FixtureTool",
                      "input": {"literal": "λ"}, "extra": None}})
emit({"type": "control_response", "response": {"subtype": "success", "request_id": "orphan",
                                                "response": None}})
pathlib.Path("ready").touch()
if config.get("orphan_result", False):
    emit({"type": "result", "subtype": "success", "is_error": False,
          "session_id": "synthetic-session", "uuid": "orphan-terminal", "result": "ORPHAN"})
    pathlib.Path("orphan-sent").touch()
for line in sys.stdin:
    frame = json.loads(line)
    with open("seen.jsonl", "a") as seen:
        seen.write(json.dumps(frame) + "\n")
    if frame.get("type") == "control_response" and config.get("managed", False):
        permission_response_count += 1
        pathlib.Path("permission-response-" + str(permission_response_count)).touch()
        if config.get("permission_eof", False):
            sys.exit(0)
        emit({"type": "fixture/permission_received", "response": frame["response"]})
        continue
    if frame.get("type") == "control_request" and frame.get("request", {}).get("subtype") == "interrupt":
        with peer_lock:
            cases = config.get("control_cases", [{}])
            case = cases[min(control_count, len(cases) - 1)]
            control_count += 1
            request_id = frame["request_id"]
            if case.get("mode") == "eof":
                sys.exit(0)
            if case.get("mode") == "malformed":
                emit({"type": "control_response", "response": {"request_id": request_id}})
                continue
            if active is None or case.get("mode") == "error":
                emit({"type": "control_response", "response": {"request_id": request_id,
                      "subtype": "error", "error": case.get("error", "synthetic interrupt rejection")}})
                continue
            subtype = "future-response" if case.get("mode") == "unknown" else "success"
            response = {"type": "control_response", "response": {"request_id": request_id,
                        "subtype": subtype, "response": {"kept": True}}}
            active["interrupt_requested"] = True
            if case.get("mode") == "terminal-first":
                finish_active()
                delayed_controls.append(response)
            else:
                emit({"type": "control_response", "response": {"request_id": "foreign-control", "subtype": "success"}})
                emit(dict(response, parent_tool_use_id="child-tool"))
                emit(response)
                if case.get("mode") == "duplicate":
                    emit(response)
                if case.get("complete_after_ack", False):
                    finish_active()
        continue
    if config.get("managed", False) and frame.get("type") == "user":
        cases = config.get("turn_cases", [{}])
        case = cases[min(turn_count, len(cases) - 1)]
        turn_count += 1
        sid = config.get("session", "synthetic-session")
        if case.get("mode") == "changed-init":
            emit({"type": "system", "subtype": "init", "session_id": "changed-session"})
        if previous_result is not None and case.get("repeat_previous", False):
            emit(previous_result)
        emit({"type": "assistant", "session_id": sid, "parent_tool_use_id": "child-tool",
              "message": {"content": [{"type": "text", "text": "CHILD NARRATION"}]}})
        emit({"type": "result", "session_id": sid, "parent_tool_use_id": "child-tool",
              "subtype": "success", "is_error": False, "result": "CHILD RESULT"})
        emit({"type": "result", "session_id": "foreign-session", "subtype": "success",
              "is_error": False, "result": "FOREIGN RESULT"})
        emit({"type": "assistant", "session_id": sid,
              "message": {"content": [{"type": "text", "text": "Root narration"}]}})
        emit({"type": "stream_event", "session_id": sid,
              "event": {"type": "message_start"}})
        emit({"type": "stream_event", "session_id": sid,
              "event": {"type": "content_block_delta", "delta": {"type": "text_delta", "text": "Root partial"}}})
        for envelope in case.get("extra_events", []):
            emit(envelope)
        for n in range(case.get("stream_flood", 0)):
            emit({"type": "stream_event", "session_id": sid, "event": {"type": "ping", "n": n}})
            time.sleep(0.005)
        if case.get("mode") == "controlled":
            with peer_lock:
                active = {"index": turn_count, "session_id": sid}
                pathlib.Path("controlled-ready").touch()
            permissions = case.get("permissions", [])
            for n, request in enumerate(permissions):
                req = {"subtype": "can_use_tool", "tool_name": "FixtureTool"}
                if not request.get("omit_input", False):
                    req["input"] = request.get("input", {"literal": "λ\n$(literal)"})
                req.update(request.get("extra", {}))
                envelope = {"type": "control_request", "request_id": request.get("id", "permission-" + str(turn_count) + "-" + str(n)),
                            "request": req}
                if request.get("child", False):
                    envelope["parent_tool_use_id"] = "child-tool"
                if request.get("foreign", False):
                    envelope["session_id"] = "foreign-session"
                emit(envelope)
                time.sleep(0.005)
            continue
        if case.get("mode") == "gated":
            pathlib.Path("turn-ready").touch()
            while not pathlib.Path("turn-release").exists():
                time.sleep(0.01)
            pathlib.Path("turn-release").unlink()
        if case.get("mode") == "eof":
            sys.exit(0)
        if case.get("mode") == "side-flood":
            for n in range(70):
                emit({"type": "future_event", "n": n})
                time.sleep(0.005)
        result = {"type": "result", "session_id": case.get("session", sid),
                  "subtype": case.get("subtype", "success"), "is_error": case.get("is_error", False),
                  "uuid": "terminal-" + str(turn_count), "result": case.get("text", "Final managed answer")}
        if case.get("omit_session", False):
            del result["session_id"]
        if case.get("omit_result", False):
            del result["result"]
        if result["is_error"]:
            result["errors"] = ["synthetic provider failure"]
        for key in ["usage", "modelUsage", "total_cost_usd"]:
            if key in case.get("result_metadata", {}):
                result[key] = case["result_metadata"][key]
        previous_result = result
        emit(result)
        if case.get("post_result_flood"):
            # Frames that arrive after the turn's result, once the test releases them.
            pathlib.Path("post-result").touch()
            while not pathlib.Path("post-result-release").exists():
                time.sleep(0.01)
            pathlib.Path("post-result-release").unlink()
            for n in range(case["post_result_flood"]):
                emit({"type": "fixture/flood", "n": n})
        continue
    action = frame.get("action", "echo")
    if action == "eof":
        sys.stderr.write("synthetic duplex EOF\n")
        sys.stderr.flush()
        sys.exit(0)
    if action == "invalid":
        print(config.get("frame", "{invalid"), flush=True)
        continue
    if action == "oversized":
        sys.stdout.write("x" * (1024 * 1024 + 1))
        sys.stdout.flush()
        continue
    if action == "flood":
        for n in range(frame.get("count", 100)):
            emit({"type": "fixture/flood", "n": n})
        continue
    if action == "results":
        # Root results with no turn, as a peer replaying earlier work might send.
        for n in range(frame.get("count", 1)):
            previous_result = {"type": "result", "session_id": config.get("session", "synthetic-session"),
                               "subtype": "success", "is_error": False, "uuid": "idle-result-" + str(n),
                               "result": "IDLE RESULT"}
            emit(previous_result)
        continue
    if action == "requests":
        for n in range(frame.get("count", 1)):
            emit({"type": "control_request", "request_id": "idle-request-" + str(n),
                  "request": {"subtype": "can_use_tool", "tool_name": "FixtureTool", "input": {"n": n}}})
        continue
    if action == "pause":
        pathlib.Path("paused").touch()
        emit({"type": "fixture/paused"})
        while not pathlib.Path("read-release").exists():
            time.sleep(0.01)
    else:
        emit({"type": "fixture/echo", "input": frame})
