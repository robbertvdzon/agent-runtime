#!/usr/bin/env python3
"""Beperkte native sessie-REST API met verplichte wederzijdse TLS."""
from __future__ import annotations

import argparse
import json
import logging
import os
from pathlib import Path
import re
import ssl
import signal
import threading
import time
import tempfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit, parse_qs
import jsonschema
from common import NativeError, Projects, Store, identifier, redact
from codex_provider import CodexProvider
from claude_provider import ClaudeProvider


def schema(properties, required=()):
    return {"type": "object", "properties": properties, "required": list(required), "additionalProperties": False}


TEXT = {"type": "string", "minLength": 1, "maxLength": 16000}
ID = {"type": "string", "pattern": "^[A-Za-z0-9_-]{1,128}$"}
REQUEST_ID = {"requestId": ID}
SCHEMAS = {
    "start": schema({**REQUEST_ID, "engine": {"enum": ["codex", "claude"]}, "project": ID, "message": TEXT,
        "model": {"type": "string", "minLength": 1, "maxLength": 100}, "title": {"type": "string", "minLength": 1, "maxLength": 200}}, ("requestId", "engine", "project", "message")),
    "message": schema({**REQUEST_ID, "message": TEXT, "expectedTurnId": ID}, ("requestId", "message")),
    "interrupt": schema({**REQUEST_ID, "turnId": ID}, ("requestId",)),
    "reply": schema({**REQUEST_ID, "decision": {"enum": ["accept", "decline", "cancel"]}, "answers": {"type": "object", "maxProperties": 20,
        "additionalProperties": {"type": "string", "maxLength": 4000}}}, ("requestId",)),
    "handoff": schema(REQUEST_ID, ("requestId",)),
    "project_create": schema({**REQUEST_ID, "project": {"type": "string", "pattern": "^[A-Za-z0-9][A-Za-z0-9_-]{0,80}$"}}, ("requestId", "project")),
}


class Service:
    def __init__(self, config, providers=None):
        self.projects = Projects(Path(config["gitRoot"]))
        self.store = Store(Path(config["stateFile"]))
        self.host_id = config["hostId"]
        self.providers = providers if providers is not None else {
            "codex": CodexProvider(Path(config["codexSocket"]), self.projects, self.store),
            "claude": ClaudeProvider(self.projects, self.store, config.get("claudeCli")),
        }

    def provider(self, engine):
        if engine not in self.providers:
            raise NativeError("INVALID_ENGINE", "Kies codex of claude", 400)
        return self.providers[engine]

    def status(self):
        active, unknown = 0, False
        claude = self.providers.get("claude")
        if hasattr(claude, "sessions"):
            active += sum(s.get("status") in ("CONNECTING", "RUNNING") for s in list(claude.sessions.values()))
        codex = self.providers.get("codex")
        if hasattr(codex, "rpc"):
            try:
                codex.connect()
                for session_id in codex.rpc("thread/loaded/list", {}).get("data", []):
                    thread = codex.rpc("thread/read", {"threadId": session_id, "includeTurns": False}).get("thread", {})
                    if self.projects.contains(thread.get("cwd")) and thread.get("status", {}).get("type") == "active": active += 1
            except Exception: unknown = True
        return {"updatedAt": time.time(), "activeSessions": active, "unknown": unknown}

    def capabilities(self):
        return {"hostId": self.host_id, "gitRoot": str(self.projects.root), "transport": "mutual-TLS", "providers": {
            "codex": {"read": True, "start": True, "continueManaged": True, "steerManaged": True, "interruptManaged": True, "arbitraryExternalLiveSteer": False,
                "ui": "Gedeelde officiële Codex-daemon; verbind de desktopapp met deze host en verifieer de sessiezichtbaarheid"},
            "claude": {"read": True, "start": True, "continueManaged": True, "steerManaged": False, "interruptManaged": True, "arbitraryExternalLiveSteer": False,
                "workingDirectory": "Projectmap; gitroot blijft leescontext", "ui": "Native Claude Code/SDK-historie; afzonderlijke idle overdracht naar Desktop. Niet hetzelfde als algemene Claude-webchats"}},
            "rules": ["Alleen eigen hostaccount en ingestelde gitroot", "Geen Runtime-jobs of Docker", "Bestaande externe sessies lezen; geen tweede schrijver starten",
                "Goedkeuring alleen na concrete menselijke toestemming", "API-ontvangst bewijst geen geslaagde modelbeurt, build of deployment"]}

    def get(self, path, query):
        if path == "/native/v1/capabilities": return self.capabilities()
        if path == "/native/v1/projects": return {"projects": self.projects.list()}
        if path == "/native/v1/sessions":
            allowed = {"engine", "cursor", "limit", "search"}
            if set(query) - allowed: raise NativeError("INVALID_QUERY", "Onbekende zoekparameter", 400)
            engine = one(query, "engine", "codex"); cursor = one(query, "cursor"); search = one(query, "search")
            if search and len(search) > 200: raise NativeError("INVALID_QUERY", "Zoektekst te lang", 400)
            if cursor and len(cursor) > 1000: raise NativeError("INVALID_QUERY", "Cursor te lang", 400)
            limit = int(one(query, "limit", "50"))
            if not 1 <= limit <= 100: raise NativeError("INVALID_QUERY", "Limiet 1..100", 400)
            return self.provider(engine).list(cursor, limit, search)
        match = re.fullmatch(r"/native/v1/sessions/(codex|claude)/([A-Za-z0-9_-]{1,128})", path)
        if match:
            if set(query) - {"cursor"}: raise NativeError("INVALID_QUERY", "Onbekende zoekparameter", 400)
            return self.provider(match[1]).read(match[2], one(query, "cursor"))
        if path == "/native/v1/approvals":
            if set(query) - {"engine"}: raise NativeError("INVALID_QUERY", "Onbekende zoekparameter", 400)
            return {"approvals": self.provider(one(query, "engine", "codex")).pending_approvals()}
        raise NativeError("NOT_FOUND", "Route bestaat niet", 404)

    def post(self, path, args):
        if path == "/native/v1/sessions/start":
            validate("start", args); self.projects.target(args["project"])
            provider = self.provider(args["engine"])
            return self.store.mutate("start", args, lambda: provider.start(args))
        if path == "/native/v1/projects/create":
            validate("project_create", args)
            return self.store.mutate("project_create", args, lambda: self.create_project(args["project"]))
        match = re.fullmatch(r"/native/v1/sessions/(codex|claude)/([A-Za-z0-9_-]{1,128})/(message|interrupt|handoff)", path)
        if match:
            engine, session_id, action = match.groups(); validate(action, args)
            provider = self.provider(engine)
            self.store.managed(engine, session_id)
            if action == "handoff" and engine != "claude": raise NativeError("UNSUPPORTED", "Codex gebruikt de gedeelde daemon; geen CLI-handoff nodig", 400)
            if action == "interrupt" and engine == "codex" and "turnId" not in args: raise NativeError("INVALID_ARGUMENTS", "Codex-onderbreking vereist het actuele turnId", 400)
            return self.store.mutate(path, args, lambda: getattr(provider, action)(session_id, args))
        match = re.fullmatch(r"/native/v1/approvals/(codex|claude)/([A-Za-z0-9_-]{1,128})/reply", path)
        if match:
            validate("reply", args)
            if ("decision" in args) == ("answers" in args): raise NativeError("INVALID_ARGUMENTS", "Geef een beslissing OF antwoorden", 400)
            return self.store.mutate(path, args, lambda: self.provider(match[1]).reply(match[2], args))
        raise NativeError("NOT_FOUND", "Route bestaat niet", 404)

    def create_project(self, project):
        import subprocess
        target = self.projects.root / identifier(project)
        if target.exists() or target.is_symlink(): raise NativeError("PROJECT_EXISTS", "Projectmap bestaat al")
        target.mkdir(mode=0o755)
        subprocess.run(["git", "-c", "init.templateDir=", "init", "--", str(target)], check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=15)
        return {"created": True, "project": project, "path": str(target), "published": False}


def one(query, key, default=None):
    values = query.get(key)
    if values is None: return default
    if len(values) != 1: raise NativeError("INVALID_QUERY", "Dubbele zoekparameter", 400)
    return values[0]


def validate(action, args):
    try: jsonschema.Draft202012Validator(SCHEMAS[action]).validate(args)
    except jsonschema.ValidationError: raise NativeError("INVALID_ARGUMENTS", "Argumenten voldoen niet aan het API-schema", 400) from None


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    def log_message(self, *_): pass
    def setup(self):
        self.request.settimeout(10)
        super().setup()

    def _respond(self, status, data):
        content = json.dumps(redact(data), ensure_ascii=False).encode()
        if len(content) > 2_000_000:
            status, content = 413, b'{"error":"RESPONSE_TOO_LARGE"}'
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(content)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.end_headers(); self.wfile.write(content)

    def _handle(self, writing):
        try:
            if self.headers.get("Origin") or self.headers.get("Transfer-Encoding"):
                raise NativeError("REQUEST_REJECTED", "Browser- en chunkedverzoeken zijn niet toegestaan", 403)
            peer = self.connection.getpeercert()
            names = [value for part in peer.get("subject", ()) for key, value in part if key == "commonName"]
            if names != [self.server.client_name]: raise NativeError("CLIENT_REJECTED", "Onbekende service-identiteit", 403)
            parsed = urlsplit(self.path)
            if parsed.scheme or parsed.netloc or parsed.fragment or len(self.path) > 4096:
                raise NativeError("INVALID_PATH", "Ongeldig pad", 400)
            if writing:
                if parsed.query or self.headers.get_content_type() != "application/json":
                    raise NativeError("INVALID_REQUEST", "Schrijfactie vereist JSON zonder query", 400)
                length = int(self.headers.get("Content-Length", "0"))
                if not 0 < length <= 65536: raise NativeError("INVALID_LENGTH", "Requestgrootte 1..65536 vereist", 413)
                raw = self.rfile.read(length)
                args = json.loads(raw, parse_constant=lambda _: (_ for _ in ()).throw(ValueError()))
                result = self.server.service.post(parsed.path, args)
            else:
                result = self.server.service.get(parsed.path, parse_qs(parsed.query, keep_blank_values=True))
            self._respond(200, result)
        except NativeError as error:
            self._respond(error.status, {"error": error.code, "message": str(error)})
        except (ValueError, KeyError, TypeError):
            self._respond(400, {"error": "INVALID_REQUEST", "message": "Ongeldig verzoek"})
        except Exception as error:
            logging.warning("Native API-aanroep niet bevestigd: %s", type(error).__name__)
            self._respond(503, {"error": "OUTCOME_UNCONFIRMED", "message": "Controleer de sessiestatus vóór een nieuwe schrijfactie"})
    def do_GET(self): self._handle(False)
    def do_POST(self): self._handle(True)


class Server(ThreadingHTTPServer):
    daemon_threads = True
    def __init__(self, config, service):
        self.service, self.client_name = service, config["clientName"]
        self.tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        self.tls.minimum_version = ssl.TLSVersion.TLSv1_2
        self.tls.load_cert_chain(config["serverCertificate"], config["serverKey"])
        self.tls.load_verify_locations(config["clientCa"])
        self.tls.verify_mode = ssl.CERT_REQUIRED
        super().__init__((config["listenAddress"], int(config["port"])), Handler)
    def get_request(self):
        connection, address = super().get_request()
        connection.settimeout(5)
        try: return self.tls.wrap_socket(connection, server_side=True), address
        except Exception:
            connection.close(); raise


def main():
    parser = argparse.ArgumentParser(); parser.add_argument("--config", required=True); args = parser.parse_args()
    path = Path(args.config)
    if path.is_symlink() or path.stat().st_mode & 0o077: raise SystemExit("Config moet een regulier owner-only bestand zijn")
    config = json.loads(path.read_text())
    # Geen productie- of workeromgeving doorgeven aan native agents. Providerlogin blijft lokaal.
    allowed = {k: v for k, v in os.environ.items() if k in ("PATH", "HOME", "USER", "LOGNAME", "SHELL", "TMPDIR", "LANG", "LC_ALL", "JAVA_HOME")}
    os.environ.clear(); os.environ.update(allowed)
    os.umask(0o077)
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    server = Server(config, Service(config))
    logging.info("Native sessie-API gestart op ingestelde host; wederzijdse TLS verplicht")
    stop = threading.Event()
    def write_status():
        while not stop.is_set():
            try:
                status = server.service.status()
                path = Path(config["statusFile"]); path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
                fd, temporary = tempfile.mkstemp(dir=path.parent, prefix=".status-")
                with os.fdopen(fd, "w") as stream: json.dump(status, stream)
                os.chmod(temporary, 0o600); os.replace(temporary, path)
            except Exception: logging.warning("Native status niet bevestigd")
            stop.wait(15)
    threading.Thread(target=write_status, daemon=True).start()
    signal.signal(signal.SIGTERM, lambda *_: threading.Thread(target=server.shutdown, daemon=True).start())
    try: server.serve_forever()
    finally:
        stop.set(); server.server_close()
        claude = server.service.providers.get("claude")
        if hasattr(claude, "close"): claude.close()


if __name__ == "__main__": main()
