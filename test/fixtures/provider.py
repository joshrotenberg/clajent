#!/usr/bin/env python3
"""Synthetic CLI double. These are invented events, NOT captured provider output."""
import json
import os
import pathlib
import signal
import sys
import time

args = sys.argv[1:]
config = json.loads(pathlib.Path("fixture.json").read_text())
mode = config.get("mode", "success")
if mode == "termination-handled":
    def terminate(signum, frame):
        pathlib.Path("termination-seen").write_text(str(signum))
        # A gate lets the test observe the stopping phase without racing exit.
        while not pathlib.Path("cleanup-release").exists():
            time.sleep(0.01)
        pathlib.Path("cleanup-complete").touch()
        sys.exit(0)
    signal.signal(signal.SIGTERM, terminate)
    signal.signal(signal.SIGINT, lambda signum, frame: pathlib.Path("interrupt-seen").touch())
elif mode == "termination-ignored":
    signal.signal(signal.SIGTERM, signal.SIG_IGN)
    signal.signal(signal.SIGINT, signal.SIG_IGN)
elif mode == "interrupt-handled":
    def interrupt(signum, frame):
        pathlib.Path("interrupt-seen").touch()
        sys.exit(0)
    signal.signal(signal.SIGINT, interrupt)
elif mode == "interrupt-spawns":
    import subprocess
    def spawn(signum, frame):
        # A grandchild started during the grace that ignores SIGINT and SIGTERM.
        grandchild = subprocess.Popen(
            [sys.executable, "-c",
             "import signal, time\n"
             "signal.signal(signal.SIGINT, signal.SIG_IGN)\n"
             "signal.signal(signal.SIGTERM, signal.SIG_IGN)\n"
             "time.sleep(60)"],
            stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        pathlib.Path("grandchild-pid").write_text(str(grandchild.pid))
    signal.signal(signal.SIGINT, spawn)
    signal.signal(signal.SIGTERM, signal.SIG_IGN)
pathlib.Path("pid").write_text(str(os.getpid()))
if mode == "broken-stdin-gated":
    os.close(0)
    prompt = ""
else:
    prompt = sys.stdin.read()
pathlib.Path("seen.json").write_text(json.dumps({"argv": args, "cwd": os.getcwd(), "stdin": prompt}))
if mode == "exit-leaving-child":
    import subprocess
    child = subprocess.Popen(["/bin/sleep", "30"], stdin=subprocess.DEVNULL,
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    pid_file = pathlib.Path("child-pid.tmp")
    pid_file.write_text(str(child.pid))
    pid_file.rename("child-pid")
    deadline = time.monotonic() + 10
    while not pathlib.Path("release").exists() and time.monotonic() < deadline:
        time.sleep(0.01)
    if not pathlib.Path("release").exists():
        child.kill()
        child.wait()
        sys.exit(1)
if config.get("record_context"):
    # The environment, when set the CODEX_HOME the runner generated (each
    # entry's link target, a directory's entry names, or a file's text), and
    # the appended prompt file.
    home = {}
    if os.environ.get("CODEX_HOME"):
        for entry in sorted(pathlib.Path(os.environ["CODEX_HOME"]).iterdir()):
            home[entry.name] = ({"link": os.readlink(entry)} if entry.is_symlink()
                                else {"dir": sorted(p.name for p in entry.iterdir())} if entry.is_dir()
                                else {"text": entry.read_text()})
    prompt_file = None
    if "--append-system-prompt-file" in args:
        path = args[args.index("--append-system-prompt-file") + 1]
        prompt_file = {"path": path, "text": pathlib.Path(path).read_text()}
    pathlib.Path("context.json").write_text(json.dumps({"env": dict(os.environ), "codex_home": home,
                                                        "prompt_file": prompt_file}))
claude = "--print" in args
sid = config.get("session", "synthetic-session" if claude else
                 "c5bcce9c-3562-4d6f-b665-447d9b410333")

def emit(event):
    print(json.dumps(event), flush=True)

if config.get("gate_init"):
    deadline = time.monotonic() + 10
    while not pathlib.Path("init-release").exists() and time.monotonic() < deadline:
        time.sleep(0.01)

if not config.get("omit_session_start", False):
    emit({"type": "system", "subtype": "init", "session_id": sid} if claude else
         {"type": "thread.started", "thread_id": sid})
emit({"type": "assistant", "message": {"content": [{"type": "text", "text": "Narration, not the final answer"}]}} if claude else
     {"type": "item.completed", "item": {"type": "agent_message", "text": "Narration, not the final answer"}})
emit({"type": "future.native.event", "arbitrary": {"kept": True}})
for event in config.get("extra_events", []):
    emit(event)
if mode in ("frame-sized", "frame-oversized-gated"):
    pathlib.Path("ready").touch()
    prefix = b'{"type":"future.native.event","payload":"'
    suffix = b'"}'
    fill = config.get("frame_fill", "x").encode("utf-8")
    budget = config["frame_size"] - len(prefix) - len(suffix)
    payload = fill * (budget // len(fill)) + b"x" * (budget % len(fill))
    sys.stdout.buffer.write(prefix + payload + suffix + config.get("frame_ending", "\n").encode())
    sys.stdout.buffer.flush()
    if mode == "frame-oversized-gated":
        while not pathlib.Path("release").exists():
            time.sleep(0.01)
if mode == "observer-flood-gated":
    pathlib.Path("ready").touch()
    while not pathlib.Path("release").exists():
        time.sleep(0.01)
    for i in range(500):
        emit({"type": "future.native.event", "sequence": i})
if mode == "malformed-gated":
    pathlib.Path("ready").touch()
    late = {"type": "assistant", "message": {"content": [{"type": "text", "text": "AFTER FAILURE"}]}} if claude else \
           {"type": "item.completed", "item": {"type": "agent_message", "text": "AFTER FAILURE"}}
    terminal = {"type": "result", "subtype": "success", "is_error": False,
                "result": "AFTER FAILURE", "session_id": sid} if claude else {"type": "turn.completed"}
    # All later frames are already buffered when the malformed frame is read.
    print("{invalid json\n" + json.dumps(late) + "\n" + json.dumps(terminal), flush=True)
if mode == "malformed":
    print("{invalid json", flush=True)
if mode == "flood":
    for _ in range(500):
        sys.stderr.write("x" * 1024)
        emit({"type": "future.native.event", "payload": "y" * 1024})
    sys.stderr.flush()
pathlib.Path("ready").touch()
if "write_file" in config:
    pathlib.Path(config["write_file"]).write_text("written by the double")
if mode in ("gated", "malformed-gated", "broken-stdin-gated",
            "termination-handled", "termination-ignored",
            "interrupt-handled", "interrupt-spawns"):
    while not pathlib.Path("release").exists():
        time.sleep(0.01)
if mode == "progress-gated":
    # A bounded silence/pulse gate for snapshot and idle-timeout tests.
    deadline = time.monotonic() + 10
    next_event = time.monotonic()
    while not pathlib.Path("release").exists() and time.monotonic() < deadline:
        pulse = pathlib.Path("pulse")
        if pulse.exists() or (config.get("steady") and time.monotonic() >= next_event):
            pulse.unlink(missing_ok=True)
            emit({"type": "future.native.event"})
            next_event = time.monotonic() + 0.1
        time.sleep(0.01)
text = config.get("text", "Terminal answer")
if claude:
    terminal = {"type": "result", "subtype": "success", "is_error": False,
                "result": text, "session_id": sid}
    if "data" in config:
        terminal["structured_output"] = config["data"]
    if "cost" in config:
        terminal["total_cost_usd"] = config["cost"]
    if mode == "native-failure":
        terminal.update(subtype="error_during_execution", is_error=True,
                        result=config.get("error", "native failed"))
    if mode == "capacity":
        terminal.update(is_error=True, api_error_status=529, result="API Error: 529 overloaded")
    if mode == "usage-limit":
        # Modeled on Claude Code 2.1.314 at a usage limit (its stream-json
        # schema and a recorded session): a <synthetic> assistant message with
        # the typed api_error and its rate_limit_info, then a failed result
        # with api_error, and exit 1.
        info = {"status": "rejected", "rateLimitType": config.get("limit_type", "five_hour"),
                "overageStatus": "rejected", "overageDisabledReason": "org_level_disabled",
                "isUsingOverage": False}
        if "resets_at" in config:
            info["resetsAt"] = config["resets_at"]
        text = "You've hit your session limit · resets 1pm (America/Los_Angeles)"
        emit({"type": "assistant", "parent_tool_use_id": None, "session_id": sid,
              "message": {"model": "<synthetic>", "role": "assistant",
                          "content": [{"type": "text", "text": text}]},
              "error": "rate_limit", "is_api_error_message": True, "api_error_status": 429,
              "api_error": "usage_limit_reached", "api_error_params": {"rate_limit_info": info}})
        terminal.update(is_error=True, api_error_status=429, api_error="usage_limit_reached", result=text)
    if mode == "continued":
        # A background task notification continues the invocation after a
        # first result. Usage is per segment; total_cost_usd is cumulative.
        emit({"type": "result", "subtype": "success", "is_error": False, "result_index": 0,
              "result": "Waiting for the background task", "session_id": sid,
              "usage": {"input_tokens": 10, "output_tokens": 20}, "total_cost_usd": 0.5})
        emit({"type": "system", "subtype": "task_notification", "status": "completed",
              "session_id": sid})
        emit({"type": "system", "subtype": "init", "session_id": sid})
        terminal.update(result_index=1, usage={"input_tokens": 1, "output_tokens": 2},
                        total_cost_usd=0.75,
                        origin={"kind": "task-notification"})
    if mode != "missing-terminal":
        emit(terminal)
else:
    if mode == "standalone-error":
        emit({"type": "error", "message": "standalone native error", "details": {"code": "kept"}})
        sys.exit(1)
    if mode == "capacity":
        emit({"type": "turn.failed", "error": {"message": json.dumps(
            {"type": "error", "status": 503, "error": {"type": "server_error", "message": "overloaded"}})}})
        sys.exit(1)
    if mode == "usage-limit":
        # Modeled on Codex at a usage limit (recorded session rollouts): the
        # exec stream carries only the message, and the session rollout's
        # task_complete event has the typed codex_error_info. The rollout is written only under the codex_home
        # the fixture names, never under CODEX_HOME, which links a real home.
        message = ("You’ve hit your usage limit. Visit https://chatgpt.com/codex/settings/usage "
                   "to purchase more credits or try again at Oct 3rd, 2026 11:04 AM.")
        if "codex_home" in config:
            now = time.time()
            day = pathlib.Path(config["codex_home"], "sessions", time.strftime("%Y/%m/%d", time.localtime(now)))
            day.mkdir(parents=True, exist_ok=True)
            records = [{"type": "session_meta",
                        "payload": {"id": sid, "originator": "codex_exec", "cli_version": "0.165.0", "source": "exec"}},
                       {"type": "event_msg",
                        "payload": {"type": "task_complete", "turn_id": "01a18a62-0000-7000-8000-000000000001",
                                    "last_agent_message": None,
                                    "error": {"message": message, "codex_error_info": "usage_limit_exceeded"},
                                    "started_at": int(now), "completed_at": int(now), "duration_ms": 0}}]
            stamp = time.strftime("%Y-%m-%dT%H-%M-%S", time.localtime(now))
            pathlib.Path(day, "rollout-" + stamp + "-" + sid + ".jsonl").write_text(
                "".join(json.dumps(r) + "\n" for r in records))
        emit({"type": "error", "message": message})
        emit({"type": "turn.failed", "error": {"message": message}})
        sys.exit(1)
    if mode == "invalid-schema":
        emit({"type": "turn.failed", "error": {"message": json.dumps(
            {"type": "error", "status": 400,
             "error": {"code": "invalid_json_schema", "message": "invalid schema"}})}})
        sys.exit(1)
    if mode != "missing-final":
        path = pathlib.Path(args[args.index("--output-last-message") + 1])
        if "artifact_size" in config:
            prefix = b'"' if config.get("artifact_structured", False) else b""
            suffix = prefix
            budget = config["artifact_size"] - len(prefix) - len(suffix)
            fill = config.get("artifact_fill", "λ").encode("utf-8")
            path.write_bytes(prefix + fill * (budget // len(fill)) + b"x" * (budget % len(fill)) + suffix)
        else:
            path.write_text(json.dumps(config["data"]) if "data" in config else text)
        pathlib.Path("artifact-info.json").write_text(json.dumps({"path": str(path)}))
    if mode == "symlink":
        pathlib.Path(config["outside"]).mkdir(exist_ok=True)
        pathlib.Path(config["outside"], "keep.txt").write_text("do not delete")
        path.unlink()
        path.symlink_to(config["outside"], target_is_directory=True)
    if mode == "symlink-file":
        path.unlink()
        path.symlink_to(config["outside_file"])
    if mode == "native-failure":
        emit({"type": "turn.failed", "error": {"message": "native failed"}})
    elif mode != "missing-terminal":
        emit({"type": "turn.completed"})
time.sleep(config.get("exit_delay", 0))
sys.exit(7 if mode == "nonzero" else 1 if mode in ("capacity", "usage-limit") else 0)
