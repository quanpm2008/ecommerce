import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib.util
from pathlib import Path
import ssl
import sys
import tempfile
import threading
import unittest

SCRIPTS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))
spec = importlib.util.spec_from_file_location("ssm_access", SCRIPTS / "ssm-access.py")
access = importlib.util.module_from_spec(spec)
spec.loader.exec_module(access)


class Upstream(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_GET(self):
        body = b'{"status":"UP"}'
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Set-Cookie", "session=one; HttpOnly; Secure; SameSite=Lax")
        self.send_header("Set-Cookie", "csrf=two; Secure; SameSite=Lax")
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", "0")))
        self.send_response(201)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


class SsmAccessTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temp = tempfile.TemporaryDirectory()
        cls.cert, cls.key = access._certificate(Path(cls.temp.name) / "access")

    @classmethod
    def tearDownClass(cls):
        cls.temp.cleanup()

    def setUp(self):
        self.upstream = ThreadingHTTPServer(("127.0.0.1", 0), Upstream)
        self.upstream.daemon_threads = True
        self.thread = threading.Thread(target=self.upstream.serve_forever, daemon=True)
        self.thread.start()
        self.server, self.proxy_thread = access._serve(self.upstream.server_port, 0, self.cert, self.key)
        self.addCleanup(access._stop_server, self.upstream, self.thread)
        self.addCleanup(access._stop_server, self.server, self.proxy_thread)

    def client(self, trusted=True):
        context = ssl.create_default_context(cafile=str(self.cert)) if trusted else ssl.create_default_context()
        connection = http.client.HTTPSConnection("127.0.0.1", self.server.server_port, context=context, timeout=3)
        self.addCleanup(connection.close)
        return connection

    def test_real_tls_health_and_multiple_secure_cookies_are_preserved(self):
        connection = self.client()
        connection.request("GET", "/actuator/health")
        response = connection.getresponse()
        self.assertEqual(response.status, 200)
        self.assertEqual(response.read(), b'{"status":"UP"}')
        cookies = [v for k, v in response.getheaders() if k.lower() == "set-cookie"]
        self.assertEqual(cookies, ["session=one; HttpOnly; Secure; SameSite=Lax", "csrf=two; Secure; SameSite=Lax"])
        self.assertEqual(self.server.server_address[0], "127.0.0.1")
        self.assertEqual(self.key.stat().st_mode & 0o777, 0o600)

    def test_untrusted_certificate_is_rejected(self):
        with self.assertRaises(ssl.SSLCertVerificationError):
            self.client(trusted=False).request("GET", "/actuator/health")

    def test_post_body_is_forwarded_exactly_across_streaming_blocks(self):
        body = b'{"value":"' + b"a" * 131072 + b'"}'
        connection = self.client()
        connection.request("POST", "/api/v1/private-trial", body=body, headers={"Content-Type": "application/json"})
        response = connection.getresponse()
        self.assertEqual(response.status, 201)
        self.assertEqual(response.read(), body)

    def test_upstream_outage_returns_real_failure_not_health_success(self):
        access._stop_server(self.upstream, self.thread)
        connection = self.client()
        connection.request("GET", "/actuator/health")
        response = connection.getresponse()
        self.assertEqual(response.status, 502)
        self.assertIn(b"Private SSM upstream unavailable", response.read())

    def test_duplicate_content_length_is_rejected_before_forwarding(self):
        connection = self.client()
        connection.putrequest("POST", "/api/v1/private-trial")
        connection.putheader("Content-Length", "0")
        connection.putheader("Content-Length", "1")
        connection.endheaders()
        response = connection.getresponse()
        self.assertEqual(response.status, 400)
        self.assertIn(b"request framing", response.read())

    def test_existing_tls_files_are_not_overwritten(self):
        with self.assertRaisesRegex(access.OperationError, "TLS files already exist"):
            access._certificate(self.cert.parent)


if __name__ == "__main__":
    unittest.main()
