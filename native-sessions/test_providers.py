import asyncio
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from common import Store, Projects, NativeError
from codex_provider import CodexProvider
from claude_provider import ClaudeProvider


class ProviderBoundaryTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(); self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name) / "git"; self.root.mkdir()
        (self.root / "target").mkdir(); (self.root / "other").mkdir()
        self.projects = Projects(self.root); self.store = Store(Path(self.temp.name) / "state.sqlite")

    def test_codex_uses_live_observation_and_actual_agent_message_type(self):
        provider = CodexProvider(Path("/unused.sock"), self.projects, self.store)
        thread = {"id": "chat", "cwd": str(self.root), "status": {"type": "active"}}
        provider._metadata = lambda _: thread
        provider.rpc = lambda *_: {"data": [{"id": "turn", "status": "interrupted", "items": [
            {"type": "agentMessage", "text": "Antwoord"}, {"type": "reasoning", "text": "Geheim"}]}]}
        first = provider.read("chat")
        self.assertEqual("unknownWhileActive", first["turns"][0]["status"])
        provider.observed_turns[("chat", "turn")] = "completed"
        result = provider.read("chat")
        self.assertEqual("completed", result["turns"][0]["status"])
        self.assertEqual([{"role": "assistant", "text": "Antwoord", "turnId": "turn"}], result["messages"])
        self.assertNotIn("Geheim", str(result))

    def test_claude_disallows_cross_project_writes_and_secret_reads(self):
        provider = ClaudeProvider(self.projects, self.store, "/unused")
        self.addCleanup(provider.close)
        target = self.root / "target"
        def hook(name, path):
            return asyncio.run(provider._pre_tool(target, {"tool_name": name, "tool_input": {"file_path": str(path)}}))
        self.assertEqual({}, hook("Read", self.root / "other" / "README.md"))
        self.assertEqual({}, hook("Write", target / "app.py"))
        for name, path in [("Write", self.root / "other" / "app.py"), ("Read", target / ".env"),
                ("Read", target / ".keys" / "key"), ("Read", target.parent.parent / "outside")]:
            self.assertEqual("deny", hook(name, path)["hookSpecificOutput"]["permissionDecision"])

    def test_claude_pending_history_has_real_process_status_and_external_state_is_unknown(self):
        provider = ClaudeProvider(self.projects, self.store, "/unused")
        self.addCleanup(provider.close)
        self.store.register("claude", "chat", "target")
        provider.sessions["chat"] = {"status": "RUNNING", "error": None}
        with patch("claude_provider.get_session_info", return_value=None):
            result = provider.read("chat")
        self.assertEqual("RUNNING", result["session"]["status"])
        self.assertEqual([], result["messages"])
        info = SimpleNamespace(session_id="external", cwd=str(self.root / "other"), custom_title=None, summary="Titel", last_modified=0)
        self.assertTrue(provider._summary(info)["externalActivityUnknown"])
        self.assertFalse(provider._summary(info)["managed"])


if __name__ == "__main__": unittest.main()
