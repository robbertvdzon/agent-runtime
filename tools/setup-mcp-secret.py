# /// script
# requires-python = ">=3.11"
# dependencies = ["bcrypt>=4,<6"]
# ///
"""Maak een afzonderlijke productie-SealedSecret; nooit credentials spiegelen naar previews.

uv run tools/setup-mcp-secret.py --owner ... --callback https://chatgpt.com/connector/oauth/...
Maakt alleen lokale bestanden. Past niets in het cluster toe. Toont geen geheimen.
"""
import argparse
import hashlib
import re
import base64
import json
import os
from pathlib import Path
import secrets
import subprocess
from urllib.parse import urlsplit
import bcrypt

root = Path(__file__).resolve().parents[1]
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--owner", required=True)
parser.add_argument("--codex-model", required=True)
parser.add_argument("--claude-model", required=True)
parser.add_argument("--callback", required=True)
parser.add_argument("--base", default="https://agent-runtime.vdzonsoftware.nl")
args = parser.parse_args()
callback, base = urlsplit(args.callback), urlsplit(args.base)
assert callback.scheme == "https" and callback.hostname in {"chatgpt.com", "chat.openai.com"}
assert callback.port in (None, 443) and not callback.username and not callback.fragment
assert base.scheme == "https" and base.hostname and not base.path and not base.query and not base.fragment and not base.username
assert "@" in args.owner and "\n" not in args.owner

private = root / ".keys/mcp-chatgpt-client.env"
private.parent.mkdir(mode=0o700, exist_ok=True)
subprocess.run(["git", "check-ignore", "--quiet", str(private)], cwd=root, check=True)
if private.exists():
    assert private.stat().st_mode & 0o077 == 0, "Credentialbestand moet alleen voor de eigenaar leesbaar zijn"
    values = dict(line.split("=", 1) for line in private.read_text().splitlines() if "=" in line)
    assert values["AR_MCP_OWNER"] == args.owner.lower() and values["AR_MCP_CALLBACK_URL"] == args.callback and values["AR_MCP_PUBLIC_URL"] == args.base, "Bestaande configuratie wijkt af; overschrijf of roteer deze niet stilzwijgend"
else:
    raw = secrets.token_urlsafe(48)
    values = {"AR_MCP_ENABLED": "true", "AR_MCP_PUBLIC_URL": args.base, "AR_MCP_OWNER": args.owner.lower(),
        "AR_MCP_CALLBACK_URL": args.callback, "AR_MCP_CLIENT_SECRET_HASH": "{bcrypt}" + bcrypt.hashpw(raw.encode(), bcrypt.gensalt(rounds=12)).decode(),
        "AR_MCP_CODEX_MODEL": args.codex_model, "AR_MCP_CLAUDE_MODEL": args.claude_model,
        "AR_MCP_STORAGE_KEY": base64.b64encode(secrets.token_bytes(32)).decode(), "MCP_CLIENT_SECRET": raw}
    fd = os.open(private, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
    with os.fdopen(fd, "w") as stream:
        stream.write("".join(f"{key}={value}\n" for key, value in values.items()))
assert bcrypt.checkpw(values["MCP_CLIENT_SECRET"].encode(), values["AR_MCP_CLIENT_SECRET_HASH"].removeprefix("{bcrypt}").encode())
secret = {"apiVersion": "v1", "kind": "Secret", "metadata": {"name": "agent-runtime-mcp", "namespace": "agent-runtime"},
    "type": "Opaque", "stringData": {key: value for key, value in values.items() if key.startswith("AR_MCP_")}}
cert = root.parent / "robberts-infrastructure/manifests/cluster-bootstrap/cluster-cert.pem"
assert cert.is_file()
sealed = subprocess.run(["kubeseal", "--cert", str(cert), "--format", "yaml"], input=json.dumps(secret), text=True, capture_output=True, check=True)
output = root / "deploy/production/sealed-secret-mcp.yaml"
output.write_text(sealed.stdout)
patch = root / "deploy/production/mcp.yaml"
revision = hashlib.sha256(sealed.stdout.encode()).hexdigest()[:16]
manifest = patch.read_text()
if "mcp.config.vdzon.nl/revision:" in manifest:
    manifest = re.sub(r'mcp.config.vdzon.nl/revision: \"?[^\n\"]+\"?', 'mcp.config.vdzon.nl/revision: "' + revision + '"', manifest)
else:
    manifest = manifest.replace("  template:\n    spec:", "  template:\n    metadata:\n      annotations:\n        mcp.config.vdzon.nl/revision: \"" + revision + "\"\n    spec:")
patch.write_text(manifest)
print("Afzonderlijke SealedSecret gemaakt. Geen clusterwijziging. Clientgeheim blijft uitsluitend in het genegeerde bestand .keys/mcp-chatgpt-client.env (0600).")
