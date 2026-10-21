#!/usr/bin/env python3
"""Synthetic zstd-shaped CLI for deterministic process-contract tests, not a codec."""
import json
import os
import pathlib
import sys
import time

args = sys.argv[1:]
if (len(args) != 6 or args[:3] != ["-d", "-c", "-q"]
        or args[4] != "--"
        or not pathlib.Path(args[5]).is_absolute()):
    sys.exit(91)
if os.read(0, 1) != b"":
    sys.exit(92)
spec = json.loads(pathlib.Path(args[5]).read_text(encoding="utf-8"))
if args[3] != f"-M{spec.get('memory_mib', 64)}MiB":
    sys.exit(93)
sys.stderr.buffer.write(b"diagnostic " * spec.get("stderr_repeat", 0))
sys.stderr.buffer.flush()
if spec.get("invalid_utf8"):
    sys.stdout.buffer.write(b"\xff\n")
sys.stdout.buffer.write(spec.get("text", "").encode("utf-8") * spec.get("repeat", 1))
sys.stdout.buffer.flush()
if spec.get("sleep"):
    time.sleep(spec["sleep"])
sys.exit(spec.get("exit", 0))
