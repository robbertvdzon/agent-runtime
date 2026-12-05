#!/usr/bin/env python3
"""LaunchAgent-entrypoint; start de officiële daemon en vervolgens de beperkte REST-adapter."""
import argparse
import json
import os
from pathlib import Path
import subprocess
import sys

parser = argparse.ArgumentParser(); parser.add_argument("--config", required=True); args = parser.parse_args()
config = json.loads(Path(args.config).read_text())
os.chdir(config["gitRoot"])
result = subprocess.run([config["codexCli"], "app-server", "daemon", "start"], capture_output=True, timeout=40)
if result.returncode:
    raise SystemExit("Codex-daemon kon niet worden gestart; controleer de lokale CLI-login en daemonstatus")
os.execv(sys.executable, [sys.executable, str(Path(__file__).with_name("native_api.py")), "--config", args.config])
