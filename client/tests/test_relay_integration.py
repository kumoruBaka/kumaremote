"""Integration tests: real relay + fake phone + real controller.

The fake phone implements docs/PROTOCOL.md in full: hello exchange, ECDH,
HKDF, AES-GCM, pairing approval, and a stub command dispatcher. The relay
runs as the real Node server on a random port.
"""

import base64
import json
import os
import re
import socket
import stat
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer

CLIENT_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RELAY_DIR = os.path.join(os.path.dirname(CLIENT_DIR), "relay")
sys.path.insert(0, CLIENT_DIR)

import kuma_remote as kr  # noqa: E402

# Smallest valid JPEG (1x1), used as the fake screenshot.
TINY_JPEG = base64.b64decode(
    "/9j/4AAQSkZJRgABAQEASABIAAD/2wBDAP//////////////////////////////////////////////////////////////////////////////////////"
    "2wBDAf//////////////////////////////////////////////////////////////////////////////////////wAARCAABAAEDASIAAhEBAxEB/8QAFAAB"
    "AAAAAAAAAAAAAAAAAAAACf/EABQQAQAAAAAAAAAAAAAAAAAAAAD/xAAUAQEAAAAAAAAAAAAAAAAAAAAA/8QAFBEB"
    "AAAAAAAAAAAAAAAAAAAAAP/aAAwDAQACEQMRAD8AvwH/2Q==")
SECRET_MARKER = "SECRET-MARKER-9f27c1-do-not-leak"

relay_process = None
relay_port = None


def setUpModule():
    global relay_process, relay_port
    env = dict(os.environ, PORT="0", HOST="127.0.0.1")
    relay_process = subprocess.Popen(
        ["node", os.path.join(RELAY_DIR, "server.js")],
        env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    line = relay_process.stdout.readline()
    match = re.search(r"port=(\d+)", line)
    if not match:
        raise RuntimeError(f"relay did not start: {line}")
    relay_port = int(match.group(1))


def tearDownModule():
    relay_process.terminate()
    relay_process.wait(timeout=5)


def relay_url(port=None):
    return f"ws://127.0.0.1:{port or relay_port}"


class RecordingProxy:
    """TCP proxy that records every byte, to prove the relay path only
    ever carries ciphertext for command payloads."""

    def __init__(self, target_port):
        self.target_port = target_port
        self.recorded = bytearray()
        self.lock = threading.Lock()
        self.listener = socket.socket()
        self.listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.listener.bind(("127.0.0.1", 0))
        self.listener.listen(5)
        self.port = self.listener.getsockname()[1]
        self.thread = threading.Thread(target=self._accept_loop, daemon=True)
        self.thread.start()

    def _accept_loop(self):
        while True:
            try:
                client, _ = self.listener.accept()
            except OSError:
                return
            upstream = socket.create_connection(("127.0.0.1", self.target_port))
            for source, sink in ((client, upstream), (upstream, client)):
                threading.Thread(target=self._pump, args=(source, sink),
                                 daemon=True).start()

    def _pump(self, source, sink):
        try:
            while True:
                data = source.recv(65536)
                if not data:
                    break
                with self.lock:
                    self.recorded += data
                sink.sendall(data)
        except OSError:
            pass
        finally:
            try:
                sink.shutdown(socket.SHUT_WR)
            except OSError:
                pass

    def close(self):
        self.listener.close()


class FakePhone(threading.Thread):
    """A phone-side implementation of docs/PROTOCOL.md with a stub
    dispatcher. Records what it executed so tests can assert on it."""

    def __init__(self, room, approve=True):
        super().__init__(daemon=True)
        self.room = room
        self.approve = approve
        self.executed = []
        self.pre_approval_requests = []
        self.pair_label = None
        self.fingerprint = None
        self.error = None
        self.ws = kr.WebSocketClient(
            f"{relay_url()}/ws?role=phone&room={room}", timeout=10)

    def run(self):
        try:
            self._serve()
        except Exception as err:  # recorded for assertions, not swallowed
            self.error = err

    def _serve(self):
        private_key, phone_pub = kr.generate_keypair()
        aesgcm = None
        approved = False
        last_id = 0
        while True:
            frame = self.ws.recv_json(timeout=15)
            frame_type = frame.get("type")
            if frame_type == "peer-joined":
                continue
            if frame_type == "peer-left":
                return
            if frame_type == "hello" and frame.get("role") == "controller":
                controller_pub = base64.b64decode(frame["pub"])
                aesgcm, self.fingerprint = kr.derive_session_key(
                    private_key, controller_pub, phone_pub, controller_pub)
                self.ws.send_json({
                    "type": "hello", "role": "phone",
                    "pub": base64.b64encode(phone_pub).decode()})
                continue
            if frame_type != "enc" or aesgcm is None:
                continue
            message = kr.decrypt_json(aesgcm, frame, "controller->phone")
            if message.get("type") == "pair-request":
                self.pair_label = message.get("label")
                approved = self.approve
                answer = "pair-approved" if approved else "pair-denied"
                self.ws.send_json(kr.encrypt_json(
                    aesgcm, {"type": answer}, "phone->controller"))
                continue
            if message.get("type") == "request":
                if not approved:
                    # Protocol rule: no command runs before approval.
                    self.pre_approval_requests.append(message)
                    continue
                if message["id"] <= last_id:
                    continue
                last_id = message["id"]
                self.executed.append(message)
                self.ws.send_json(kr.encrypt_json(
                    aesgcm, self._dispatch(message), "phone->controller"))

    def _dispatch(self, message):
        path = message["path"]
        base = {"type": "response", "id": message["id"], "status": 200}
        if path == "/api/status":
            return {**base, "contentType": "application/json",
                    "body": {"ok": True, "model": "fake-phone", "battery": 87}}
        if path.startswith("/api/shot.jpg"):
            return {**base, "contentType": "image/jpeg",
                    "bodyBase64": base64.b64encode(TINY_JPEG).decode()}
        if path in ("/api/tap", "/api/text", "/api/longpress", "/api/swipe",
                    "/api/key", "/api/launch"):
            return {**base, "contentType": "application/json",
                    "body": {"ok": True, "echo": message.get("body")}}
        if path == "/api/apps":
            return {**base, "contentType": "application/json",
                    "body": {"ok": True, "apps": [{"package": "com.example.app"}]}}
        return {**base, "status": 404, "contentType": "application/json",
                "body": {"ok": False, "error": "unknown path"}}

    def close(self):
        self.ws.close()


def start_phone(room, approve=True):
    phone = FakePhone(room, approve=approve)
    phone.start()
    return phone


class RelayIntegrationTest(unittest.TestCase):
    def test_full_session_and_ciphertext_only_on_the_wire(self):
        proxy = RecordingProxy(relay_port)
        phone = start_phone("ROOMFULL1")
        session = kr.RelaySession(relay_url(proxy.port), "ROOMFULL1",
                                  label="test-controller", timeout=10,
                                  pair_timeout=10)
        try:
            session.connect_and_pair()
            self.assertEqual(session.fingerprint, phone.fingerprint)
            self.assertEqual(phone.pair_label, "test-controller")

            status, _, body = session.request("GET", "/api/status")
            self.assertEqual(status, 200)
            self.assertEqual(json.loads(body)["model"], "fake-phone")

            status, _, body = session.request(
                "POST", "/api/tap", {"x": 0.25, "y": 0.75})
            self.assertEqual(json.loads(body)["echo"], {"x": 0.25, "y": 0.75})

            status, _, body = session.request(
                "POST", "/api/text", {"text": SECRET_MARKER, "append": False})
            self.assertEqual(json.loads(body)["echo"]["text"], SECRET_MARKER)

            status, content_type, body = session.request(
                "GET", "/api/shot.jpg?quality=85")
            self.assertEqual(content_type, "image/jpeg")
            self.assertEqual(body, TINY_JPEG)

            # Request ids increased within the session.
            ids = [entry["id"] for entry in phone.executed]
            self.assertEqual(ids, sorted(ids))
            self.assertEqual(len(set(ids)), len(ids))
        finally:
            session.close()
            phone.close()
            proxy.close()
        # The secret travelled inside an encrypted frame: the phone got it,
        # but the recorded wire bytes never contain it.
        self.assertNotIn(SECRET_MARKER.encode(), bytes(proxy.recorded))

    def test_cli_status_and_shot(self):
        phone = start_phone("ROOMCLI01")
        try:
            result = subprocess.run(
                [sys.executable, os.path.join(CLIENT_DIR, "kuma_remote.py"),
                 "--relay", relay_url(), "--room", "ROOMCLI01",
                 "--label", "cli-test", "status"],
                capture_output=True, text=True, timeout=30)
            self.assertEqual(result.returncode, 0, result.stderr)
            payload = json.loads(result.stdout)
            self.assertTrue(payload["ok"])
            self.assertEqual(payload["result"]["model"], "fake-phone")
            self.assertIn("session fingerprint:", result.stderr)
            self.assertIn(phone.fingerprint, result.stderr)
        finally:
            phone.close()

        phone = start_phone("ROOMCLI02")
        try:
            with tempfile.TemporaryDirectory() as tmp:
                out = os.path.join(tmp, "shot.jpg")
                result = subprocess.run(
                    [sys.executable, os.path.join(CLIENT_DIR, "kuma_remote.py"),
                     "--relay", relay_url(), "--room", "ROOMCLI02",
                     "shot", out],
                    capture_output=True, text=True, timeout=30)
                self.assertEqual(result.returncode, 0, result.stderr)
                payload = json.loads(result.stdout)
                self.assertEqual(payload["bytes"], len(TINY_JPEG))
                with open(out, "rb") as handle:
                    self.assertEqual(handle.read(), TINY_JPEG)
        finally:
            phone.close()

    def test_request_before_approval_is_not_executed(self):
        phone = start_phone("ROOMEARLY")
        ws = kr.WebSocketClient(
            f"{relay_url()}/ws?role=controller&room=ROOMEARLY", timeout=10)
        try:
            joined = ws.recv_json(timeout=10)
            self.assertEqual(joined, {"type": "peer-joined", "role": "phone"})
            private_key, controller_pub = kr.generate_keypair()
            ws.send_json({"type": "hello", "role": "controller",
                          "pub": base64.b64encode(controller_pub).decode(),
                          "label": "early-test"})
            hello = ws.recv_json(timeout=10)
            phone_pub = base64.b64decode(hello["pub"])
            aesgcm, _ = kr.derive_session_key(
                private_key, phone_pub, phone_pub, controller_pub)

            # A command before pair-request and approval must not run.
            ws.send_json(kr.encrypt_json(aesgcm, {
                "type": "request", "id": 1, "method": "POST",
                "path": "/api/tap", "body": {"x": 0.5, "y": 0.5}},
                "controller->phone"))
            time.sleep(0.5)
            self.assertEqual(phone.executed, [])
            self.assertEqual(len(phone.pre_approval_requests), 1)

            # After approval the same kind of request runs.
            ws.send_json(kr.encrypt_json(
                aesgcm, {"type": "pair-request", "label": "early-test"},
                "controller->phone"))
            answer = kr.decrypt_json(aesgcm, ws.recv_json(timeout=10),
                                     "phone->controller")
            self.assertEqual(answer["type"], "pair-approved")
            ws.send_json(kr.encrypt_json(aesgcm, {
                "type": "request", "id": 2, "method": "POST",
                "path": "/api/tap", "body": {"x": 0.5, "y": 0.5}},
                "controller->phone"))
            response = kr.decrypt_json(aesgcm, ws.recv_json(timeout=10),
                                       "phone->controller")
            self.assertEqual(response["status"], 200)
            self.assertEqual(len(phone.executed), 1)
        finally:
            ws.close()
            phone.close()

    def test_pair_denied(self):
        phone = start_phone("ROOMDENY1", approve=False)
        session = kr.RelaySession(relay_url(), "ROOMDENY1", label="deny-test",
                                  timeout=10, pair_timeout=10)
        try:
            with self.assertRaises(kr.RemoteError) as caught:
                session.connect_and_pair()
            self.assertIn("denied", str(caught.exception))
        finally:
            session.close()
            phone.close()

    def test_duplicate_role_rejected_and_peer_left(self):
        phone = start_phone("ROOMDUPE1")
        try:
            dupe = kr.WebSocketClient(
                f"{relay_url()}/ws?role=phone&room=ROOMDUPE1", timeout=10)
            frame = dupe.recv_json(timeout=10)
            self.assertEqual(frame["type"], "error")
            self.assertIn("already has a phone", frame["error"])
            dupe.close()
        finally:
            phone.close()

        raw_phone = kr.WebSocketClient(
            f"{relay_url()}/ws?role=phone&room=ROOMLEFT1", timeout=10)
        raw_controller = kr.WebSocketClient(
            f"{relay_url()}/ws?role=controller&room=ROOMLEFT1", timeout=10)
        try:
            self.assertEqual(raw_phone.recv_json(timeout=10),
                             {"type": "peer-joined", "role": "controller"})
            self.assertEqual(raw_controller.recv_json(timeout=10),
                             {"type": "peer-joined", "role": "phone"})
            raw_controller.close()
            self.assertEqual(raw_phone.recv_json(timeout=10),
                             {"type": "peer-left", "role": "controller"})
        finally:
            raw_phone.close()
            raw_controller.close()


class DirectModeTest(unittest.TestCase):
    """Direct mode against a stub HTTP phone on localhost."""

    def test_pair_status_shot(self):
        seen = {}

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def _reply(self, status, body, content_type="application/json"):
                self.send_response(status)
                self.send_header("Content-Type", content_type)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def do_POST(self):
                length = int(self.headers.get("Content-Length", 0))
                seen[self.path] = json.loads(self.rfile.read(length) or b"{}")
                if self.path == "/api/pair":
                    self._reply(200, json.dumps(
                        {"ok": True, "token": "test-token-value"}).encode())
                else:
                    self._reply(200, b'{"ok":true}')

            def do_GET(self):
                seen["auth"] = self.headers.get("Authorization")
                if self.path == "/api/status":
                    self._reply(200, b'{"ok":true,"model":"stub"}')
                elif self.path.startswith("/api/shot.jpg"):
                    self._reply(200, TINY_JPEG, "image/jpeg")
                else:
                    self._reply(404, b'{"ok":false}')

        server = HTTPServer(("127.0.0.1", 0), Handler)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        host = f"127.0.0.1:{server.server_address[1]}"
        client = os.path.join(CLIENT_DIR, "kuma_remote.py")
        try:
            with tempfile.TemporaryDirectory() as tmp:
                token_file = os.path.join(tmp, "token")
                result = subprocess.run(
                    [sys.executable, client, "--host", host,
                     "--token-file", token_file, "--label", "direct-test",
                     "pair"],
                    capture_output=True, text=True, timeout=30)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertTrue(json.loads(result.stdout)["paired"])
                self.assertNotIn("test-token-value", result.stdout)
                mode = stat.S_IMODE(os.stat(token_file).st_mode)
                self.assertEqual(mode, 0o600)

                result = subprocess.run(
                    [sys.executable, client, "--host", host,
                     "--token-file", token_file, "status"],
                    capture_output=True, text=True, timeout=30)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(json.loads(result.stdout)["result"]["model"],
                                 "stub")
                self.assertEqual(seen["auth"], "Bearer test-token-value")

                out = os.path.join(tmp, "shot.jpg")
                result = subprocess.run(
                    [sys.executable, client, "--host", host,
                     "--token-file", token_file, "shot", out],
                    capture_output=True, text=True, timeout=30)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(json.loads(result.stdout)["bytes"],
                                 len(TINY_JPEG))
        finally:
            server.shutdown()


if __name__ == "__main__":
    unittest.main()
