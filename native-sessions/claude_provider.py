"""Persistente Claude Code-sessies via de officiële Agent SDK, buiten Dockerjobs."""
from __future__ import annotations

import asyncio
import json
from pathlib import Path
import shutil
import subprocess
import threading
import uuid
from claude_agent_sdk import (ClaudeAgentOptions, ClaudeSDKClient, ResultMessage, SystemMessage,
    PermissionResultAllow, PermissionResultDeny, list_sessions, get_session_info, get_session_messages, fork_session, HookMatcher)
from common import NativeError, Projects, Store, identifier, redact


class ClaudeProvider:
    def __init__(self, projects: Projects, store: Store, cli: str | None = None):
        self.projects, self.store = projects, store
        self.cli = cli or shutil.which("claude")
        self.loop = asyncio.new_event_loop()
        self.sessions, self.approvals = {}, {}
        self.worker = threading.Thread(target=self.loop.run_forever, daemon=True)
        self.worker.start()

    def _call(self, coroutine):
        return asyncio.run_coroutine_threadsafe(coroutine, self.loop).result(timeout=30)

    def models(self):
        return [{"id": "provider_default", "default": True, "note": "Bestaande Claude Code-modelkeuze; geen fallbackmodel"}]

    def list(self, cursor=None, limit=50, search=None):
        offset = int(cursor or 0)
        if offset < 0 or offset > 100000: raise NativeError("INVALID_CURSOR", "Ongeldige cursor", 400)
        rows = list_sessions(limit=limit, offset=offset)
        selected = [s for s in rows if self.projects.contains(s.cwd) and (not search or search.lower() in (s.custom_title or s.summary or "").lower())]
        return {"sessions": [self._summary(s) for s in selected], "nextCursor": str(offset + limit) if len(rows) == limit else None,
            "coverage": "Lokale Claude Code-/SDK-historie op deze host; geen algemene claude.ai-chatgeschiedenis. Gebruik nextCursor, ook bij een lege gefilterde pagina"}

    def _summary(self, info):
        session_id = info.session_id
        state = self.sessions.get(session_id)
        try: self.store.managed("claude", session_id); managed = True
        except NativeError: managed = False
        return redact({"id": session_id, "title": info.custom_title or info.summary, "cwd": info.cwd, "updatedAt": info.last_modified,
            "managed": managed, "status": state.get("status") if state else "NOT_LOADED", "externalActivityUnknown": state is None, "liveSteer": False,
            "uiHandoff": "Claude Desktop-overdracht is afzonderlijk en beëindigt API-schrijfrecht"})

    def _info(self, session_id):
        identifier(session_id)
        info = get_session_info(session_id)
        if not info or not self.projects.contains(info.cwd):
            raise NativeError("SESSION_NOT_FOUND", "Sessie niet gevonden binnen de gitroot", 404)
        return info

    def read(self, session_id, cursor=None):
        try: info = self._info(session_id)
        except NativeError as error:
            state = self.sessions.get(session_id)
            if error.code != "SESSION_NOT_FOUND" or state is None: raise
            managed = self.store.managed("claude", session_id)
            return {"session": {"id": session_id, "cwd": str(self.projects.target(managed["project"])), "managed": True,
                "status": state["status"], "error": state["error"], "externalActivityUnknown": False, "liveSteer": False},
                "messages": [], "nextCursor": None, "coverage": "Provider heeft lokale gesprekshistorie nog niet gepubliceerd; lees later opnieuw"}
        offset = int(cursor or 0)
        if offset < 0 or offset > 100000: raise NativeError("INVALID_CURSOR", "Ongeldige cursor", 400)
        rows = get_session_messages(session_id, limit=41, offset=offset)
        messages = []
        for row in rows[:40]:
            content = row.message.get("content", []) if isinstance(row.message, dict) else []
            text = content if isinstance(content, str) else "\n".join(b.get("text", "") for b in content if isinstance(b, dict) and b.get("type") == "text")
            messages.append({"role": row.type, "text": text, "id": row.uuid})
        return {"session": self._summary(info), "messages": redact(messages), "nextCursor": str(offset + 40) if len(rows) > 40 else None,
            "coverage": "Gebruikers-/assistenttekst; geen verborgen redenering of ruwe toolresultaten"}

    def start(self, args):
        target = self.projects.target(args["project"])
        if not self.cli: raise NativeError("PROVIDER_OFFLINE", "Claude Code ontbreekt", 503)
        session_id = str(uuid.uuid4())
        self.store.register("claude", session_id, args["project"])
        return self._call(self._launch(session_id, target, args, resume=False))

    async def _launch(self, session_id, target, args, resume):
        state = {"status": "CONNECTING", "client": None, "ready": asyncio.Event(), "pendingTurns": 0, "error": None}
        self.sessions[session_id] = state
        state["task"] = asyncio.create_task(self._run(session_id, target, args, resume, state))
        await asyncio.wait_for(state["ready"].wait(), 25)
        if state["error"]:
            raise NativeError("PROVIDER_REJECTED", "Claude-sessie kon niet worden geopend; controleer de gewone CLI-login", 503)
        return {"engine": "claude", "sessionId": session_id, "accepted": True, "status": state["status"], "liveSteer": False}

    async def _run(self, session_id, target, args, resume, state):
        try:
            settings = self.settings(target)
            options = ClaudeAgentOptions(cwd=str(target), cli_path=self.cli,
                session_id=None if resume else session_id, resume=session_id if resume else None,
                permission_mode="acceptEdits", setting_sources=[], strict_mcp_config=True, mcp_servers={},
                system_prompt={"type": "preset", "preset": "claude_code", "append": "Werk uitsluitend aan " + str(target) + ". Leescontext staat onder " + str(self.projects.root) + ". Andere repositories onder de gitroot zijn leescontext. Lees eerst projectinstructies. Geen productie-debugcredentials, geen automatische publicatie of uitrol. Vraag ontbrekende toestemming; omzeil geen weigering."},
                settings=json.dumps(settings), can_use_tool=lambda name, data, context: self._approval(session_id, name, data),
                hooks={"PreToolUse": [HookMatcher(hooks=[lambda data, tool_id, context: self._pre_tool(target, data)])]},
                model=None if args.get("model") in (None, "provider_default") else args["model"], fallback_model=None,
                stderr=lambda _: None, enable_file_checkpointing=True)
            async with ClaudeSDKClient(options=options) as client:
                state["client"] = client
                state["pendingTurns"] = 1; state["status"] = "RUNNING"
                await client.query(args["message"])
                state["ready"].set()
                async for message in client.receive_messages():
                    if isinstance(message, SystemMessage) and message.subtype == "init":
                        if message.data.get("session_id") != session_id:
                            raise NativeError("SESSION_MISMATCH", "Provider opende een ander gesprek", 500)
                    if isinstance(message, ResultMessage):
                        state["pendingTurns"] = max(0, state["pendingTurns"] - 1)
                        state["status"] = "FAILED" if message.is_error else ("RUNNING" if state["pendingTurns"] else "TURN_COMPLETED")
                        state["error"] = ("PROVIDER_TURN_FAILED:" + message.subtype) if message.is_error else None
        except Exception:
            state["status"] = "FAILED"; state["error"] = "PROVIDER_CONNECTION_FAILED"
        finally:
            state["ready"].set(); state["client"] = None
            for key, approval in list(self.approvals.items()):
                if approval["sessionId"] == session_id:
                    if not approval["future"].done(): approval["future"].set_result(False)
                    self.approvals.pop(key, None)

    def settings(self, target):
        root = str(self.projects.root)
        return {"sandbox": {"enabled": True, "failIfUnavailable": True, "autoAllowBashIfSandboxed": True,
            "allowUnsandboxedCommands": False, "excludedCommands": [],
            "network": {"allowedDomains": ["github.com", "*.github.com", "*.githubusercontent.com", "repo.maven.apache.org", "plugins.gradle.org", "services.gradle.org", "registry.npmjs.org", "pub.dev", "storage.googleapis.com", "pypi.org", "files.pythonhosted.org", "localhost", "127.0.0.1"], "allowLocalBinding": True},
            "filesystem": {"denyRead": [str(Path.home()), root + "/**/*.env", root + "/**/.env*", root + "/**/.keys", root + "/**/*.p12", root + "/**/*.pem"],
                "allowRead": [root], "denyWrite": [], "allowWrite": []}},
            "permissions": {"allow": ["Read(//" + root.lstrip('/') + "/**)"], "deny": ["Read(//" + root.lstrip('/') + "/**/*.env)", "Read(//" + root.lstrip('/') + "/**/.keys/**)", "Read(//" + root.lstrip('/') + "/**/.env*)", "Read(//" + root.lstrip('/') + "/**/*.p12)", "Read(//" + root.lstrip('/') + "/**/*.pem)"]}}

    async def _pre_tool(self, target, data):
        target = target.resolve()
        name, args = data.get("tool_name", ""), data.get("tool_input", {})
        path = args.get("file_path") or args.get("path") or args.get("notebook_path")
        if path:
            candidate = (target / path).resolve()
            sensitive = any(part == ".keys" for part in candidate.parts) or candidate.suffix in (".env", ".pem", ".p12") or candidate.name.startswith(".env") or candidate.name in ("secrets.env", "properties.env", "project-credentials.env")
            writing = name in ("Write", "Edit", "MultiEdit", "NotebookEdit")
            if sensitive or not self.projects.contains(str(candidate)) or (writing and not candidate.is_relative_to(target)):
                return {"hookSpecificOutput": {"hookEventName": "PreToolUse", "permissionDecision": "deny", "permissionDecisionReason": "Pad valt buiten toegestane projectactie of bevat secrets"}}
        return {}

    async def _approval(self, session_id, name, data):
        if len(self.approvals) >= 100:
            return PermissionResultDeny(message="Te veel openstaande vragen")
        key = uuid.uuid4().hex; future = self.loop.create_future()
        self.approvals[key] = {"sessionId": session_id, "tool": name, "input": redact(data), "future": future}
        try:
            allowed = await asyncio.wait_for(future, 600)
            return PermissionResultAllow() if allowed else PermissionResultDeny(message="Niet goedgekeurd door Robbert")
        except asyncio.TimeoutError:
            return PermissionResultDeny(message="Goedkeuring verlopen")
        finally:
            self.approvals.pop(key, None)

    def message(self, session_id, args):
        managed = self.store.managed("claude", session_id)
        if args.get("expectedTurnId"):
            raise NativeError("LIVE_STEER_UNSUPPORTED", "Claude heeft hier geen geverifieerde live-steer-API. Gebruik een vervolgbericht of onderbreek expliciet")
        state = self.sessions.get(session_id)
        if not state or not state["client"]:
            self._info(session_id)
            return self._call(self._launch(session_id, self.projects.target(managed["project"]), args, resume=True))
        return self._call(self._message(session_id, args))

    async def _message(self, session_id, args):
        state = self.sessions[session_id]
        state["pendingTurns"] += 1; state["status"] = "RUNNING"
        await state["client"].query(args["message"])
        return {"accepted": True, "sessionId": session_id, "delivery": "SDK-user-message", "liveSteer": False}

    def interrupt(self, session_id, args):
        self.store.managed("claude", session_id)
        return self._call(self._interrupt(session_id))

    async def _interrupt(self, session_id):
        state = self.sessions.get(session_id)
        if not state or not state["client"]:
            raise NativeError("SESSION_NOT_RUNNING", "Geen actief door deze API beheerd Claude-proces")
        await state["client"].interrupt()
        return {"accepted": True, "sessionId": session_id, "status": "INTERRUPT_REQUESTED"}

    def pending_approvals(self):
        async def current():
            return [{"approvalId": key, "sessionId": a["sessionId"], "tool": a["tool"], "input": a["input"]} for key, a in self.approvals.items()]
        return self._call(current())

    def reply(self, approval_id, args):
        return self._call(self._reply(approval_id, args))

    async def _reply(self, approval_id, args):
        a = self.approvals.get(identifier(approval_id))
        if not a or a["future"].done(): raise NativeError("APPROVAL_GONE", "Goedkeuringsvraag is niet meer actief")
        self.store.managed("claude", a["sessionId"])
        decision = args.get("decision")
        if decision not in ("accept", "decline", "cancel"): raise NativeError("INVALID_DECISION", "Ongeldige beslissing", 400)
        a["future"].set_result(decision == "accept")
        return {"accepted": True, "approvalId": approval_id}

    def handoff(self, session_id, args):
        self.store.managed("claude", session_id); self._info(session_id)
        return self._call(self._handoff(session_id))

    async def _handoff(self, session_id):
        state = self.sessions.get(session_id)
        if state and state["status"] not in ("TURN_COMPLETED", "FAILED"):
            raise NativeError("SESSION_BUSY", "Onderbreek of wacht tot de beurt klaar is vóór UI-overdracht")
        if state and state["client"]:
            state["task"].cancel()
            await asyncio.gather(state["task"], return_exceptions=True)
        self.store.handoff("claude", session_id)
        process = subprocess.Popen([self.cli, "--desktop", "--resume", session_id], cwd=self._info(session_id).cwd,
            stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, start_new_session=True)
        return {"accepted": True, "sessionId": session_id, "status": "UI_HANDOFF_REQUESTED", "apiWriteAccess": False, "note": "CLI-handoff aangevraagd; zichtbaarheid in de desktopapp afzonderlijk controleren"}

    def close(self):
        async def shutdown():
            tasks = [s["task"] for s in self.sessions.values() if s.get("task") and not s["task"].done()]
            for task in tasks: task.cancel()
            if tasks: await asyncio.gather(*tasks, return_exceptions=True)
        self._call(shutdown())
        self.loop.call_soon_threadsafe(self.loop.stop)
        self.worker.join(timeout=5)
        if not self.worker.is_alive(): self.loop.close()
