#!/usr/bin/env python3
"""Versioned owner-only installatie. Geen wijziging aan de bestaande Runtime-worker."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import plistlib
import shutil
import subprocess
import sys
import time

LABEL = "nl.vdzon.agent-factory.native"
FILES = ["common.py", "codex_provider.py", "claude_provider.py", "native_api.py", "launch_native.py", "requirements.txt"]


def main():
    parser = argparse.ArgumentParser(); parser.add_argument("--config", type=Path, required=True)
    parser.add_argument("--replace-idle", action="store_true"); args = parser.parse_args()
    if sys.platform != "darwin": raise SystemExit("Deze installer is uitsluitend voor macOS")
    config_path = args.config.resolve(strict=True)
    if args.config.is_symlink() or config_path.stat().st_mode & 0o077: raise SystemExit("Config moet owner-only zijn, zonder symlink")
    config = json.loads(config_path.read_text())
    home = Path.home(); root = home / ".local/share/robberts-native"
    root.mkdir(mode=0o700, parents=True, exist_ok=True)
    plist_path = home / "Library/LaunchAgents" / (LABEL + ".plist")
    if plist_path.exists():
        if not args.replace_idle: raise SystemExit("Al geïnstalleerd; gebruik --replace-idle na controle van actieve sessies")
        status = json.loads(Path(config["statusFile"]).read_text())
        if time.time() - status["updatedAt"] > 45 or status.get("unknown") or status.get("activeSessions", 0):
            raise SystemExit("Niet vervangen: sessies actief of status niet zeker/actueel")
    source = Path(__file__).resolve().parent
    digest = hashlib.sha256(b"".join((source / name).read_bytes() for name in FILES)).hexdigest()[:20]
    release = root / "releases" / digest
    release.mkdir(mode=0o700, parents=True, exist_ok=True)
    for name in FILES:
        destination = release / name
        if destination.exists() and destination.read_bytes() != (source / name).read_bytes(): raise SystemExit("Release-inhoud wijkt af")
        if not destination.exists(): shutil.copyfile(source / name, destination); destination.chmod(0o600)
    python = release / "venv/bin/python"
    if not python.exists():
        subprocess.run([sys.executable, "-m", "venv", str(release / "venv")], check=True)
        subprocess.run([str(python), "-m", "pip", "install", "--disable-pip-version-check", "-r", str(release / "requirements.txt")], check=True)
    logs = home / "Library/Logs/robberts-native"; logs.mkdir(mode=0o700, parents=True, exist_ok=True)
    plist_path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    data = {"Label": LABEL, "ProgramArguments": [str(python), str(release / "launch_native.py"), "--config", str(config_path)],
        "WorkingDirectory": config["gitRoot"], "RunAtLoad": True, "KeepAlive": True, "ThrottleInterval": 15, "Umask": 0o077,
        "EnvironmentVariables": {"PATH": "/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin", "HOME": str(home), "USER": home.name},
        "StandardOutPath": str(logs / "native.log"), "StandardErrorPath": str(logs / "native-error.log")}
    target = "gui/" + str(os.getuid())
    previous = plist_path.read_bytes() if plist_path.exists() else None
    if previous:
        subprocess.run(["launchctl", "bootout", target + "/" + LABEL], check=True, capture_output=True)
        # bootout retourneert voordat launchd de oude registratie volledig heeft opgeruimd.
        for _ in range(50):
            if subprocess.run(["launchctl", "print", target + "/" + LABEL], capture_output=True).returncode: break
            time.sleep(0.1)
    with plist_path.open("wb") as stream: plistlib.dump(data, stream)
    plist_path.chmod(0o600)
    for attempt in range(6):
        started = subprocess.run(["launchctl", "bootstrap", target, str(plist_path)], capture_output=True)
        if started.returncode == 0: break
        if subprocess.run(["launchctl", "print", target + "/" + LABEL], capture_output=True).returncode == 0:
            raise SystemExit("LaunchAgentstatus onzeker; controleer launchctl vóór opnieuw installeren")
        time.sleep(0.5)
    else:
        if previous:
            plist_path.write_bytes(previous); plist_path.chmod(0o600)
            subprocess.run(["launchctl", "bootstrap", target, str(plist_path)], capture_output=True)
        raise SystemExit("Nieuwe LaunchAgent niet bevestigd; vorige configuratie hersteld indien beschikbaar")
    print(json.dumps({"label": LABEL, "release": digest, "startsAfterLogin": True, "workingDirectory": config["gitRoot"]}))


if __name__ == "__main__": main()
