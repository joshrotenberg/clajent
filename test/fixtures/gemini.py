#!/usr/bin/env python3
"""Synthetic Gemini CLI double. These are invented events, NOT captured provider output.

It follows the shapes Gemini CLI 0.74.1 printed with --output-format stream-json:
init, message (role, content, delta), tool_use, tool_result and result.
fixture.json in the working directory selects what it does."""
import json
import os
import pathlib
import sys
import time

args = sys.argv[1:]
config = json.loads(pathlib.Path("fixture.json").read_text())
mode = config.get("mode", "success")
pathlib.Path("pid").write_text(str(os.getpid()))

if mode == "signed-out":
    sys.stderr.write("Please set an Auth method in your settings.json or specify one of the "
                     "following environment variables before running: GEMINI_API_KEY\n")
    sys.exit(41)
if mode == "untrusted":
    sys.stderr.write("Gemini CLI is not running in a trusted directory. To proceed, either use "
                     "`--skip-trust`, or trust this directory in interactive mode.\n")
    sys.exit(55)

prompt = sys.stdin.read()
pathlib.Path("seen.json").write_text(json.dumps({"argv": args, "cwd": os.getcwd(), "stdin": prompt}))


def value(flag):
    return args[args.index(flag) + 1] if flag in args else None


def emit(event):
    print(json.dumps(event), flush=True)


sid = config.get("session", value("--resume") or value("--session-id")
                 or "7d1f0c52-4a51-4a0e-9d57-0d4b8f6a2c11")
stats = config.get("stats", {"total_tokens": 120, "input_tokens": 100, "output_tokens": 5,
                             "cached": 40, "input": 60, "duration_ms": 7, "tool_calls": 0,
                             "models": {"synthetic-model": {"total_tokens": 120}}})

if not config.get("omit_init", False):
    emit({"type": "init", "session_id": sid, "model": value("--model") or "auto"})
emit({"type": "message", "role": "user", "content": prompt})
for event in config.get("extra_events", []):
    emit(event)

if mode == "gated":
    emit({"type": "message", "role": "assistant", "content": "working", "delta": True})
    pathlib.Path("ready").touch()
    while not pathlib.Path("release").exists():
        time.sleep(0.01)

if mode == "tools":
    emit({"type": "message", "role": "assistant", "content": "I will read the file.", "delta": True})
    emit({"type": "tool_use", "tool_name": "read_file", "tool_id": "read_file__call_1",
          "parameters": {"file_path": "note.txt"}})
    emit({"type": "tool_result", "tool_id": "read_file__call_1", "status": "success", "output": ""})

if mode == "error":
    sys.stderr.write("Error when talking to Gemini API\n")
    emit({"type": "result", "status": "error",
          "error": {"type": "Error", "message": "[API Error: synthetic model failure]"},
          "stats": {"total_tokens": 0, "input_tokens": 0, "output_tokens": 0, "cached": 0}})
    sys.exit(1)

if mode != "no-text":
    for chunk in config.get("chunks", ["FOUR"]):
        emit({"type": "message", "role": "assistant", "content": chunk, "delta": True})
if mode != "no-result":
    emit({"type": "result", "status": config.get("status", "success"), "stats": stats})
sys.exit(config.get("exit", 0))
