"""Officiële JSON-RPC API via de Unix-WebSocket van de gedeelde Codex-daemon."""
from __future__ import annotations

import json
from pathlib import Path
import threading
import uuid
from websockets.sync.client import unix_connect
from common import NativeError, Projects, Store, identifier, redact


class CodexProvider:
    def __init__(self, socket: Path, projects: Projects, store: Store):
        self.socket, self.projects, self.store = socket, projects, store
        self.ws = None
        self.lock, self.send_lock = threading.RLock(), threading.Lock()
        self.pending, self.approvals = {}, {}
        self.unsupported_methods = set()
        self.observed_turns = {}
        self.connect_lock = threading.Lock()

    def connect(self):
        with self.connect_lock:
            if self.ws is not None:
                return
            self.ws = unix_connect(str(self.socket), open_timeout=5, max_size=8_000_000)
            threading.Thread(target=self._read_loop, daemon=True).start()
            self.rpc("initialize", {"clientInfo": {"name": "robberts-native", "version": "1.0"}, "capabilities": {"experimentalApi": True}})
            self._send({"method": "initialized", "params": {}})

    def _send(self, message):
        with self.send_lock:
            if self.ws is None:
                raise NativeError("PROVIDER_OFFLINE", "Codex-daemon niet verbonden", 503)
            self.ws.send(json.dumps(message))

    def rpc(self, method, params):
        request_id = "ra-" + uuid.uuid4().hex
        wait = threading.Event()
        with self.lock:
            if len(self.pending) >= 50:
                raise NativeError("PROVIDER_BUSY", "Te veel gelijktijdige providerverzoeken", 503)
            self.pending[request_id] = [wait, None]
        try:
            self._send({"id": request_id, "method": method, "params": params})
            if not wait.wait(25):
                raise NativeError("PROVIDER_TIMEOUT", "Providerantwoord niet bevestigd; controleer de sessiestatus", 504)
            with self.lock:
                response = self.pending[request_id][1]
            if not response or "error" in response:
                self.last_error = redact(response.get("error")) if response else None
                raise NativeError("PROVIDER_REJECTED", "Codex heeft deze API-aanroep niet bevestigd")
            result = response.get("result", {})
            if method == "turn/start" and result.get("turn", {}).get("id"):
                turn = result["turn"]
                with self.lock:
                    self.observed_turns.setdefault((params["threadId"], turn["id"]), turn.get("status", "inProgress"))
            return result
        finally:
            with self.lock:
                self.pending.pop(request_id, None)

    def _read_loop(self):
        try:
            for raw in self.ws:
                message = json.loads(raw)
                with self.lock:
                    if message.get("id") in self.pending:
                        item = self.pending[message["id"]]; item[1] = message; item[0].set()
                    elif message.get("method") in ("turn/started", "turn/completed"):
                        params = message.get("params", {})
                        turn = params.get("turn", {})
                        if params.get("threadId") and turn.get("id"):
                            self.observed_turns[(params["threadId"], turn["id"])] = turn.get("status")
                            while len(self.observed_turns) > 500:
                                self.observed_turns.pop(next(iter(self.observed_turns)))
                    elif "id" in message and "method" in message:
                        if message["method"] in ("item/commandExecution/requestApproval", "item/fileChange/requestApproval", "item/tool/requestUserInput") and len(self.approvals) < 100:
                            self.approvals[uuid.uuid4().hex] = message
                        else:
                            self.unsupported_methods.add(message["method"])
                            self._send({"id": message["id"], "error": {"code": -32601, "message": "Approval vereist een ondersteunde menselijke bevestiging"}})
        except Exception:
            pass
        finally:
            with self.lock:
                self.ws = None
                for item in self.pending.values():
                    item[0].set()
                self.approvals.clear()
                self.observed_turns.clear()

    def models(self):
        self.connect()
        return [{"id": m["id"], "default": m.get("isDefault", False)} for m in self.rpc("model/list", {}).get("data", [])]

    def list(self, cursor=None, limit=50, search=None):
        self.connect()
        params = {"limit": limit, "archived": False}
        if cursor: params["cursor"] = cursor
        if search: params["searchTerm"] = search
        result = self.rpc("thread/list", params)
        return {"sessions": [self._summary(t) for t in result.get("data", []) if self.projects.contains(t.get("cwd"))], "nextCursor": result.get("nextCursor"), "coverage": "Codex-sessies op deze host onder de gitroot; gebruik nextCursor, ook bij een lege gefilterde pagina"}

    def _metadata(self, session_id):
        self.connect()
        thread = self.rpc("thread/read", {"threadId": identifier(session_id), "includeTurns": False})["thread"]
        if not self.projects.contains(thread.get("cwd")):
            raise NativeError("OUTSIDE_GIT_ROOT", "Sessie valt buiten de ingestelde gitroot", 403)
        return thread

    def _summary(self, thread):
        result = {k: thread.get(k) for k in ("id", "name", "preview", "createdAt", "updatedAt", "cwd", "status", "modelProvider")}
        result["managed"] = self._managed(thread["id"])
        result["uiVisibility"] = "Afzonderlijk verifiëren in de desktopapp die met deze host verbonden is"
        return redact(result)

    def _managed(self, session_id):
        try: self.store.managed("codex", session_id); return True
        except NativeError: return False

    def read(self, session_id, cursor=None):
        thread = self._metadata(session_id)
        params = {"threadId": session_id, "limit": 20, "itemsView": "full"}
        if cursor: params["cursor"] = cursor
        turns = self.rpc("thread/turns/list", params)
        messages = []
        for turn in turns.get("data", []):
            for item in turn.get("items", []):
                if item.get("type") == "userMessage":
                    text = "\n".join(c.get("text", "") for c in item.get("content", []) if c.get("type") == "text")
                    messages.append({"role": "user", "text": text, "turnId": turn["id"]})
                elif item.get("type") in ("agentMessage", "assistantMessage"):
                    messages.append({"role": "assistant", "text": item.get("text", ""), "turnId": turn["id"]})
        return {"session": self._summary(thread), "messages": redact(messages), "runtimeStatus": thread.get("status"), "turns": [{"id": t["id"], "status": self.observed_turns.get((session_id, t["id"]),
                "unknownWhileActive" if thread.get("status", {}).get("type") == "active" and t.get("status") == "interrupted" else t.get("status")),
                "persistedStatus": t.get("status"), "observedStatus": self.observed_turns.get((session_id, t["id"])), "error": redact(t.get("error"))} for t in turns.get("data", [])], "nextCursor": turns.get("nextCursor"), "coverage": "Gebruikers-/assistenttekst; geen verborgen redenering, ruwe tooluitvoer of credentials"}

    def start(self, args):
        self.connect()
        self.rpc("account/read", {"refreshToken": False})
        target = self.projects.target(args["project"])
        params = {"cwd": str(self.projects.root), "ephemeral": False, "approvalPolicy": "on-request", "allowProviderModelFallback": False,
            "permissions": ":workspace", "runtimeWorkspaceRoots": [str(target)],
            "config": {"shell_environment_policy.inherit": "core"},
            "developerInstructions": "Werk uitsluitend aan " + str(target) + ". Andere repositories onder de gitroot zijn leescontext. Publiceer of deploy niet zonder expliciet gebruikersverzoek. Lees of deel geen secrets of productie-logincredentials. Vraag benodigde goedkeuring via de provider; omzeil geen weigering."}
        if args.get("model"): params["model"] = args["model"]
        result = self.rpc("thread/start", params)
        thread = result["thread"]
        self.store.register("codex", thread["id"], args["project"])
        if args.get("title"):
            self.rpc("thread/name/set", {"threadId": thread["id"], "name": args["title"]})
        turn = self.rpc("turn/start", {"threadId": thread["id"], "input": [{"type": "text", "text": args["message"]}]})
        return {"engine": "codex", "sessionId": thread["id"], "turnId": turn.get("turn", {}).get("id"), "accepted": True, "status": "STARTED"}

    def message(self, session_id, args):
        managed = self.store.managed("codex", session_id)
        self._metadata(session_id)
        input = [{"type": "text", "text": args["message"]}]
        if args.get("expectedTurnId"):
            result = self.rpc("turn/steer", {"threadId": session_id, "expectedTurnId": args["expectedTurnId"], "input": input})
        else:
            # Resume op dezelfde gedeelde daemon; geen tweede standalone schrijver.
            target = self.projects.target(managed["project"])
            self.rpc("thread/resume", {"threadId": session_id, "cwd": str(self.projects.root), "permissions": ":workspace", "runtimeWorkspaceRoots": [str(target)],
            "config": {"shell_environment_policy.inherit": "core"}, "approvalPolicy": "on-request"})
            result = self.rpc("turn/start", {"threadId": session_id, "input": input})
        return {"accepted": True, "sessionId": session_id, "provider": result}

    def interrupt(self, session_id, args):
        self.store.managed("codex", session_id); self._metadata(session_id)
        result = self.rpc("turn/interrupt", {"threadId": session_id, "turnId": identifier(args["turnId"])})
        return {"accepted": True, "sessionId": session_id, "provider": result}

    def pending_approvals(self):
        with self.lock:
            return [{"approvalId": key, "kind": value["method"], "request": redact(value.get("params", {}))} for key, value in self.approvals.items()]

    def reply(self, approval_id, args):
        with self.lock:
            request = self.approvals.get(identifier(approval_id))
            if not request:
                raise NativeError("APPROVAL_GONE", "Goedkeuringsvraag is niet meer actief")
            params = request.get("params", {})
            self.store.managed("codex", params["threadId"])
            if request["method"] == "item/tool/requestUserInput":
                answers = args.get("answers", {})
                questions = {q["id"] for q in params.get("questions", [])}
                if set(answers) != questions or any(not isinstance(v, str) or len(v) > 4000 for v in answers.values()):
                    raise NativeError("INVALID_ANSWERS", "Beantwoord iedere actuele vraag expliciet", 400)
                result = {"answers": {key: {"answers": [value]} for key, value in answers.items()}}
            else:
                decision = args.get("decision")
                if decision not in ("accept", "decline", "cancel"):
                    raise NativeError("INVALID_DECISION", "Kies accepteren, weigeren of annuleren", 400)
                result = {"decision": decision}
            self._send({"id": request["id"], "result": result})
            del self.approvals[approval_id]
        return {"accepted": True, "approvalId": approval_id}
