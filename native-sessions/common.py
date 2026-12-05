"""Gedeelde grenzen voor de native sessie-API; geen Runtime-jobuitvoering."""
from __future__ import annotations

from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import re
import sqlite3
import threading
import time
from typing import Any, Callable


class NativeError(Exception):
    def __init__(self, code: str, message: str, status: int = 409):
        super().__init__(message)
        self.code, self.status = code, status


def identifier(value: Any) -> str:
    if not isinstance(value, str) or not re.fullmatch(r"[A-Za-z0-9_-]{1,128}", value):
        raise NativeError("INVALID_ID", "Ongeldig id", 400)
    return value


def redact(value: Any) -> Any:
    if isinstance(value, dict):
        return {k: redact(v) for k, v in value.items() if not re.search(r"(?i)password|secret|credential|access.?token|refresh.?token|api.?key", k)}
    if isinstance(value, list):
        return [redact(v) for v in value]
    if isinstance(value, str):
        value = re.sub(r"(?i)(Bearer\s+)\S+", r"\1[REDACTED]", value)
        value = re.sub(r"(?i)((?:password|secret|token|api[_-]?key|credential)\s*[=:]\s*)[^\s,;]+", r"\1[REDACTED]", value)
        return value[:32000]
    return value


class Store:
    """Private metadata en mutatieclaims. Bij onzekere uitkomst nooit stilzwijgend opnieuw uitvoeren."""
    def __init__(self, path: Path):
        path.parent.mkdir(parents=True, mode=0o700, exist_ok=True)
        if path.is_symlink():
            raise NativeError("UNSAFE_STORE", "Opslag mag geen symlink zijn", 500)
        self.path, self.lock = path, threading.RLock()
        fd = os.open(path, os.O_CREAT | os.O_RDWR, 0o600)
        os.close(fd)
        os.chmod(path, 0o600)
        with self.db() as db:
            db.executescript("""
                CREATE TABLE IF NOT EXISTS operations (
                    key TEXT PRIMARY KEY, fingerprint TEXT NOT NULL, state TEXT NOT NULL,
                    response TEXT, created_at INTEGER NOT NULL);
                CREATE TABLE IF NOT EXISTS sessions (
                    engine TEXT NOT NULL, id TEXT NOT NULL, project TEXT NOT NULL,
                    created_at INTEGER NOT NULL, state TEXT NOT NULL DEFAULT 'MANAGED',
                    PRIMARY KEY(engine,id));
            """)

    @contextmanager
    def db(self):
        connection = sqlite3.connect(self.path, timeout=5)
        try:
            with connection:
                yield connection
        finally:
            connection.close()

    def mutate(self, action: str, args: dict, perform: Callable[[], Any]):
        request_id = identifier(args.get("requestId"))
        fingerprint = hashlib.sha256(json.dumps(args, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
        key = action + ":" + request_id
        with self.lock, self.db() as db:
            db.execute("BEGIN IMMEDIATE")
            old = db.execute("SELECT fingerprint,state,response FROM operations WHERE key=?", (key,)).fetchone()
            if old:
                if old[0] != fingerprint:
                    raise NativeError("IDEMPOTENCY_CONFLICT", "requestId heeft andere argumenten")
                if old[1] != "DONE":
                    raise NativeError("OUTCOME_UNCERTAIN", "Controleer de sessiestatus; deze opdracht wordt niet opnieuw uitgevoerd")
                return json.loads(old[2])
            db.execute("INSERT INTO operations(key,fingerprint,state,created_at) VALUES(?,?,'PENDING',?)", (key, fingerprint, int(time.time())))
        result = perform()
        encoded = json.dumps(result, ensure_ascii=False)
        if len(encoded.encode()) > 1_000_000:
            raise NativeError("RESULT_TOO_LARGE", "Uitkomst te groot; lees de sessie afzonderlijk", 500)
        with self.lock, self.db() as db:
            db.execute("UPDATE operations SET state='DONE',response=? WHERE key=? AND fingerprint=? AND state='PENDING'", (encoded, key, fingerprint))
        return result

    def register(self, engine: str, session_id: str, project: str):
        with self.lock, self.db() as db:
            db.execute("INSERT INTO sessions(engine,id,project,created_at) VALUES(?,?,?,?)", (engine, identifier(session_id), project, int(time.time())))

    def managed(self, engine: str, session_id: str) -> dict:
        with self.db() as db:
            row = db.execute("SELECT project,state FROM sessions WHERE engine=? AND id=?", (engine, identifier(session_id))).fetchone()
        if not row or row[1] != "MANAGED":
            raise NativeError("EXTERNAL_SESSION", "Deze sessie wordt elders beheerd. Lezen kan; geen tweede schrijver starten")
        return {"project": row[0], "state": row[1]}

    def handoff(self, engine: str, session_id: str):
        self.managed(engine, session_id)
        with self.lock, self.db() as db:
            db.execute("UPDATE sessions SET state='HANDED_OFF' WHERE engine=? AND id=?", (engine, session_id))


class Projects:
    def __init__(self, root: Path):
        self.root = root.resolve(strict=True)
        if not self.root.is_dir():
            raise NativeError("NO_GIT_ROOT", "Gitroot ontbreekt", 500)

    def target(self, project: str) -> Path:
        identifier(project)
        target = (self.root / project).resolve(strict=True)
        if target.parent != self.root or not target.is_dir():
            raise NativeError("INVALID_PROJECT", "Project moet direct onder de ingestelde gitroot staan", 400)
        return target

    def contains(self, cwd: str) -> bool:
        try:
            return Path(cwd).resolve().is_relative_to(self.root)
        except (ValueError, OSError, TypeError):
            return False

    def list(self) -> list[dict]:
        return [{"name": p.name, "path": str(p.resolve())} for p in sorted(self.root.iterdir())
                if not p.name.startswith('.') and p.is_dir() and p.resolve().parent == self.root]
