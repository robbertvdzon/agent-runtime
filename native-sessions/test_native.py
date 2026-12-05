import concurrent.futures
import json
from pathlib import Path
import ssl
import tempfile
import threading
import unittest
import urllib.error
import urllib.request

from common import Store, Projects, NativeError, redact
from native_api import Service, Server, validate
from generate_tls import generate, issue, write
from cryptography import x509
from cryptography.hazmat.primitives import serialization


class StoreTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(); self.addCleanup(self.temp.cleanup)
        self.path = Path(self.temp.name) / "state.sqlite"

    def test_retries_survive_restart_and_changed_arguments_are_rejected(self):
        calls = []
        def action(): calls.append(True); return {"accepted": True}
        args = {"requestId": "same", "message": "one"}
        first = Store(self.path).mutate("start", args, action)
        self.assertEqual(first, Store(self.path).mutate("start", args, action))
        self.assertEqual(1, len(calls))
        with self.assertRaises(NativeError): Store(self.path).mutate("start", {**args, "message": "two"}, action)
        self.assertEqual(0, self.path.stat().st_mode & 0o077)

    def test_parallel_claim_is_once_and_uncertain_operation_is_not_replayed(self):
        calls = []; store = Store(self.path)
        def action(): calls.append(True); return {"saved": True}
        def request(_):
            try: return store.mutate("start", {"requestId": "parallel"}, action)
            except NativeError: return None
        with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool: list(pool.map(request, range(16)))
        self.assertEqual(1, len(calls))
        def uncertain(): calls.append(True); raise RuntimeError("network lost")
        with self.assertRaises(RuntimeError): store.mutate("start", {"requestId": "unknown"}, uncertain)
        with self.assertRaises(NativeError): store.mutate("start", {"requestId": "unknown"}, uncertain)
        self.assertEqual(2, len(calls))

    def test_external_or_handed_off_session_cannot_be_written(self):
        store = Store(self.path)
        with self.assertRaises(NativeError): store.managed("claude", "external")
        store.register("claude", "owned", "project")
        self.assertEqual("project", store.managed("claude", "owned")["project"])
        store.handoff("claude", "owned")
        with self.assertRaises(NativeError): store.managed("claude", "owned")
        with self.assertRaises(NativeError): store.managed("codex", "owned")

    def test_paths_symlinks_and_schema_are_bounded(self):
        root = Path(self.temp.name) / "git"; root.mkdir(); (root / "good").mkdir()
        (root / "escape").symlink_to(root.parent, target_is_directory=True)
        projects = Projects(root)
        self.assertEqual((root / "good").resolve(), projects.target("good"))
        for path in ("../escape", "escape", "good/.."):
            with self.assertRaises((NativeError, FileNotFoundError)): projects.target(path)
        with self.assertRaises(NativeError): validate("start", {"requestId": "a", "engine": "codex", "project": "good", "message": "x", "shell": "rm"})
        with self.assertRaises(NativeError): validate("start", {"requestId": "a", "engine": "unknown", "project": "good", "message": "x"})
        self.assertNotIn("secret", json.dumps(redact({"api_key": "secret", "text": "Bearer secret"})))


class FakeProvider:
    def __init__(self): self.starts = 0
    def start(self, args): self.starts += 1; return {"accepted": True, "sessionId": "native-test"}
    def list(self, cursor, limit, search): return {"sessions": [], "nextCursor": None}
    def pending_approvals(self): return []


class TlsApiTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temp = tempfile.TemporaryDirectory(); cls.root = Path(cls.temp.name)
        cls.bundle = cls.root / "tls"; generate(cls.bundle, "127.0.0.1", "native.test")
        git = cls.root / "git"; git.mkdir(); (git / "project").mkdir()
        config = {"gitRoot": str(git), "stateFile": str(cls.root / "state.sqlite"), "hostId": "test-host", "clientName": "robberts-assistent",
            "listenAddress": "127.0.0.1", "port": 0, "serverCertificate": str(cls.bundle / "server.pem"),
            "serverKey": str(cls.bundle / "server.key"), "clientCa": str(cls.bundle / "ca.pem")}
        cls.provider = FakeProvider(); cls.service = Service(config, {"codex": cls.provider, "claude": cls.provider})
        cls.server = Server(config, cls.service); cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True); cls.thread.start()
        cls.url = f"https://127.0.0.1:{cls.server.server_port}"

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown(); cls.server.server_close(); cls.thread.join(); cls.temp.cleanup()

    def context(self, certificate=True):
        ctx = ssl.create_default_context(cafile=str(self.bundle / "ca.pem"))
        if certificate: ctx.load_cert_chain(str(self.bundle / "client.pem"), str(self.bundle / "client.key"))
        return ctx

    def request(self, path, body=None, headers=None, context=None):
        req = urllib.request.Request(self.url + path, data=None if body is None else json.dumps(body).encode(),
            headers={"Content-Type": "application/json", **(headers or {})})
        with urllib.request.urlopen(req, context=context or self.context(), timeout=10) as response:
            self.assertEqual("no-store", response.headers["Cache-Control"])
            return json.load(response)

    def test_authenticated_read_and_no_certificate_is_rejected(self):
        self.assertEqual("test-host", self.request("/native/v1/capabilities")["hostId"])
        with self.assertRaises((ssl.SSLError, urllib.error.URLError, ConnectionError)):
            self.request("/native/v1/capabilities", context=self.context(False))

    def test_wrong_service_identity_is_rejected_even_with_trusted_certificate(self):
        key = serialization.load_pem_private_key((self.bundle / "ca.key").read_bytes(), password=None)
        ca = x509.load_pem_x509_certificate((self.bundle / "ca.pem").read_bytes())
        other_key, other_cert = issue(key, ca, "other-service")
        cert_path = self.root / "other.pem"; key_path = self.root / "other.key"
        write(cert_path, other_cert.public_bytes(serialization.Encoding.PEM))
        write(key_path, other_key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))
        ctx = self.context(False); ctx.load_cert_chain(str(cert_path), str(key_path))
        with self.assertRaises(urllib.error.HTTPError) as error: self.request("/native/v1/capabilities", context=ctx)
        self.assertEqual(403, error.exception.code); error.exception.close()

    def test_http_mutation_retry_is_once_and_unknown_fields_are_rejected(self):
        args = {"requestId": "http-once", "engine": "codex", "project": "project", "message": "Test"}
        before = self.provider.starts
        first = self.request("/native/v1/sessions/start", args)
        self.assertEqual(first, self.request("/native/v1/sessions/start", args))
        self.assertEqual(before + 1, self.provider.starts)
        with self.assertRaises(urllib.error.HTTPError) as error: self.request("/native/v1/sessions/start", {**args, "unknown": True})
        self.assertEqual(400, error.exception.code); error.exception.close()
        with self.assertRaises(urllib.error.HTTPError) as error: self.request("/native/v1/sessions/start", {**args, "message": "Changed"})
        self.assertEqual(409, error.exception.code); error.exception.close()

    def test_origin_unknown_paths_and_duplicate_query_are_rejected(self):
        for path, headers, status in [("/native/v1/capabilities", {"Origin": "https://evil.test"}, 403),
            ("/native/v1/../../config", {}, 404), ("/native/v1/sessions?engine=codex&engine=claude", {}, 400)]:
            with self.assertRaises(urllib.error.HTTPError) as error: self.request(path, headers=headers)
            self.assertEqual(status, error.exception.code); error.exception.close()


if __name__ == "__main__": unittest.main()
