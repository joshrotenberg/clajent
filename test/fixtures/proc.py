#!/usr/bin/env python3
"""Synthetic local subprocesses. Never launches an agent/provider."""
import json
import os
from pathlib import Path
import signal
import sys
import threading
import time

mode = sys.argv[1]

def mark(name, value="ready"):
    Path(name).write_text(str(value), encoding="utf-8")

def wait(name):
    until = time.monotonic() + 10
    while not Path(name).exists() and time.monotonic() < until:
        time.sleep(.005)

if mode == "echo":
    print(json.dumps({"args": sys.argv[2:], "cwd": os.getcwd(),
                      "overlay": os.getenv("CLAJENT_PROC_FIXTURE"),
                      "inherited": os.getenv("PATH") is not None,
                      "stdin": sys.stdin.read()}, ensure_ascii=False))
elif mode == "fail":
    os.write(1, "partial λ".encode())
    os.write(2, b"failure details")
    sys.exit(7)
elif mode == "flood":
    def flood(fd, value):
        for _ in range(1000):
            os.write(fd, value)
    workers = [threading.Thread(target=flood, args=(1, "λ🦀".encode())),
               threading.Thread(target=flood, args=(2, b"abcdefgh"))]
    for worker in workers:
        worker.start()
    for worker in workers:
        worker.join()
elif mode in ("wait", "ignore", "graceful"):
    if mode == "ignore":
        signal.signal(signal.SIGTERM, signal.SIG_IGN)
    elif mode == "graceful":
        def stop(*_):
            mark("term-seen")
            wait("term-release")
            mark("term-cleaned")
            sys.exit(0)
        signal.signal(signal.SIGTERM, stop)
    os.write(1, b"started")
    mark("pid", os.getpid())
    mark("ready")
    wait("release")
elif mode == "pipe-holder":
    pid = os.fork()
    if pid == 0:
        mark("descendant", os.getpid())
        wait("release-descendant")
        mark("descendant-done")
        os._exit(0)
    mark("pid", os.getpid())
    wait("descendant")
    os._exit(0)
