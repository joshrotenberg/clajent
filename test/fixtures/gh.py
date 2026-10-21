#!/usr/bin/env python3
"""Synthetic gh peer. Records only fixture inputs; never contacts GitHub."""
import json
import os
from pathlib import Path
import sys

root = Path(os.environ["CLAJENT_GH_FIXTURE"])
(root / "invocation.json").write_text(json.dumps({
    "argv": sys.argv[1:], "cwd": os.getcwd(),
    "repo": os.environ.get("GH_REPO"),
    "extra": os.environ.get("CLAJENT_GH_EXTRA"),
    "path_present": bool(os.environ.get("PATH")),
}), encoding="utf-8")
reply = json.loads((root / "reply.json").read_text(encoding="utf-8"))
sys.stdout.write(reply.get("out", ""))
sys.stderr.write(reply.get("err", ""))
sys.exit(reply.get("exit", 0))
