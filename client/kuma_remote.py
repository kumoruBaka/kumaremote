#!/usr/bin/env python3
"""Kuma Remote controller.

Two modes:

Direct mode talks plain HTTP to the phone on your own private network
(for example Tailscale). Pair once, then run commands:

    kuma_remote.py --host 100.x.y.z pair
    kuma_remote.py --host 100.x.y.z status
    kuma_remote.py --host 100.x.y.z shot out.jpg
    kuma_remote.py --host 100.x.y.z tap 0.5 0.5

The host can also come from KUMA_REMOTE_HOST. There is no default host.
The pairing token is stored in KUMA_REMOTE_TOKEN_FILE or
~/.config/kuma-remote/token with mode 600. It is never printed.

Relay mode goes through a relay server (see ../relay and ../docs/PROTOCOL.md).
Commands are encrypted end to end; the phone asks its owner to approve
every session:

    kuma_remote.py --relay ws://relay-host:8787 --room CODE status
    kuma_remote.py --relay wss://relay-host:8787 --room CODE tap 0.5 0.5

Output is one compact JSON object on stdout, so scripts and AI agents can
parse it. The relay session fingerprint is printed to stderr before the
pairing request; compare it with the fingerprint shown on the phone.
"""

import argparse
import base64
import hashlib
import json
import os
import socket
import ssl
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

DEFAULT_PORT = 8765
MAX_FRAME_BYTES = 16 * 1024 * 1024


class RemoteError(Exception):
    pass


# --------------------------------------------------------------------------
# Shared command mapping: CLI command -> (method, path, body)
# --------------------------------------------------------------------------

def build_request(command, args):
    if command == "status":
        return "GET", "/api/status", None
    if command == "shot":
        return "GET", f"/api/shot.jpg?quality={args.quality}", None
    if command == "tap":
        return "POST", "/api/tap", {"x": args.x, "y": args.y}
    if command == "longpress":
        return "POST", "/api/longpress", {
            "x": args.x, "y": args.y, "duration": args.duration}
    if command == "swipe":
        return "POST", "/api/swipe", {
            "x1": args.x1, "y1": args.y1, "x2": args.x2, "y2": args.y2,
            "duration": args.duration}
    if command == "key":
        return "POST", "/api/key", {"action": args.action}
    if command == "text":
        return "POST", "/api/text", {"text": args.text, "append": args.append}
    if command == "apps":
        return "GET", "/api/apps", None
    if command == "launch":
        return "POST", "/api/launch", {"package": args.package}
    if command == "files":
        path = urllib.parse.quote(args.path)
        return "GET", f"/api/files?path={path}", None
    if command == "get":
        path = urllib.parse.quote(args.path)
        return "GET", f"/api/file?path={path}", None
    raise RemoteError(f"unknown command: {command}")


def emit(obj):
    print(json.dumps(obj, separators=(",", ":")))


def handle_response(command, args, status, content_type, body_bytes):
    """Print the result of one command. body_bytes is the raw response body."""
    if command in ("shot", "get"):
        if status != 200:
            raise RemoteError(
                f"{command} failed with HTTP {status}: "
                f"{body_bytes[:200].decode(errors='replace')}")
        out = args.out
        if command == "get" and not out:
            out = os.path.basename(args.path) or "download.bin"
        if command == "shot" and not out:
            out = "kuma-shot.jpg"
        with open(out, "wb") as handle:
            handle.write(body_bytes)
        emit({"ok": True, "status": status, "path": os.path.abspath(out),
              "bytes": len(body_bytes)})
        return 0
    text = body_bytes.decode(errors="replace")
    try:
        result = json.loads(text)
    except json.JSONDecodeError:
        result = text
    emit({"ok": 200 <= status < 300, "status": status, "result": result})
    return 0 if 200 <= status < 300 else 1


# --------------------------------------------------------------------------
# Direct mode
# --------------------------------------------------------------------------

def token_file_path(args):
    return (args.token_file
            or os.environ.get("KUMA_REMOTE_TOKEN_FILE")
            or os.path.expanduser("~/.config/kuma-remote/token"))


def load_token(args):
    try:
        with open(token_file_path(args)) as handle:
            return handle.read().strip() or None
    except FileNotFoundError:
        return None


def save_token(args, token):
    path = token_file_path(args)
    directory = os.path.dirname(path)
    if directory:
        os.makedirs(directory, mode=0o700, exist_ok=True)
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as handle:
        handle.write(token)
    os.chmod(path, 0o600)
    return path


def direct_base_url(args):
    host = args.host or os.environ.get("KUMA_REMOTE_HOST")
    if not host:
        raise RemoteError(
            "no host: pass --host HOST or set KUMA_REMOTE_HOST "
            "(the phone address on your private network)")
    if "://" in host:
        return host.rstrip("/")
    if ":" in host:
        return f"http://{host}"
    port = args.port or int(os.environ.get("KUMA_REMOTE_PORT", DEFAULT_PORT))
    return f"http://{host}:{port}"


def direct_request(args, method, path, body=None, token=None, timeout=None):
    url = direct_base_url(args) + path
    data = json.dumps(body).encode() if body is not None else None
    request = urllib.request.Request(url, data=data, method=method)
    request.add_header("Content-Type", "application/json")
    if token:
        request.add_header("Authorization", f"Bearer {token}")
    # Never route phone traffic through a proxy from the environment.
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    try:
        with opener.open(request, timeout=timeout or args.timeout) as response:
            return response.status, response.headers.get_content_type(), response.read()
    except urllib.error.HTTPError as err:
        return err.code, err.headers.get_content_type(), err.read()
    except (urllib.error.URLError, OSError) as err:
        raise RemoteError(f"cannot reach phone at {direct_base_url(args)}: {err}")


def run_direct(args):
    direct_base_url(args)  # fail early with a clear message if no host
    label = args.label or socket.gethostname()
    if args.command == "pair":
        print("waiting for pairing approval on the phone...", file=sys.stderr)
        status, _, body = direct_request(
            args, "POST", "/api/pair", {"label": label},
            timeout=max(args.timeout, args.pair_timeout))
        try:
            data = json.loads(body)
        except json.JSONDecodeError:
            data = {}
        if status == 200 and data.get("ok") and data.get("token"):
            path = save_token(args, data["token"])
            emit({"ok": True, "paired": True, "tokenFile": path})
            return 0
        raise RemoteError(f"pairing failed: HTTP {status} {data or body[:200]!r}")

    token = load_token(args)
    if not token:
        raise RemoteError("no token yet: run the pair command first")
    method, path, body = build_request(args.command, args)
    timeout = 300 if args.command == "get" else args.timeout
    status, content_type, body_bytes = direct_request(
        args, method, path, body, token=token, timeout=timeout)
    return handle_response(args.command, args, status, content_type, body_bytes)


# --------------------------------------------------------------------------
# Minimal WebSocket client (RFC 6455), standard library only
# --------------------------------------------------------------------------

def _xor_mask(data, mask):
    if not data:
        return data
    repeated = (mask * (len(data) // 4 + 1))[:len(data)]
    return (int.from_bytes(data, "big") ^ int.from_bytes(repeated, "big")) \
        .to_bytes(len(data), "big")


class WebSocketClient:
    def __init__(self, url, timeout=30):
        parsed = urllib.parse.urlparse(url)
        if parsed.scheme not in ("ws", "wss"):
            raise RemoteError(f"relay URL must start with ws:// or wss://: {url}")
        host = parsed.hostname
        if not host:
            raise RemoteError(f"relay URL has no host: {url}")
        port = parsed.port or (443 if parsed.scheme == "wss" else 80)
        path = parsed.path or "/"
        if parsed.query:
            path += "?" + parsed.query
        self.timeout = timeout
        self.buffer = b""
        self.fragment_opcode = None
        self.fragments = []
        try:
            raw = socket.create_connection((host, port), timeout=timeout)
        except OSError as err:
            raise RemoteError(f"cannot connect to relay {host}:{port}: {err}")
        if parsed.scheme == "wss":
            context = ssl.create_default_context()
            raw = context.wrap_socket(raw, server_hostname=host)
        self.sock = raw
        key = base64.b64encode(os.urandom(16)).decode()
        self._expected_accept = base64.b64encode(hashlib.sha1(
            (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()).decode()
        host_header = host if parsed.port is None else f"{host}:{port}"
        self.sock.sendall((
            f"GET {path} HTTP/1.1\r\n"
            f"Host: {host_header}\r\n"
            "Upgrade: websocket\r\n"
            "Connection: Upgrade\r\n"
            f"Sec-WebSocket-Key: {key}\r\n"
            "Sec-WebSocket-Version: 13\r\n\r\n").encode())
        self._read_handshake()

    def _read_handshake(self):
        deadline = time.monotonic() + self.timeout
        while b"\r\n\r\n" not in self.buffer:
            chunk = self._recv_raw(deadline)
            if not chunk:
                raise RemoteError("relay closed the connection during handshake")
            self.buffer += chunk
        head, self.buffer = self.buffer.split(b"\r\n\r\n", 1)
        lines = head.decode(errors="replace").split("\r\n")
        if " 101" not in lines[0]:
            raise RemoteError(f"relay handshake failed: {lines[0]}")
        headers = {}
        for line in lines[1:]:
            if ":" in line:
                name, value = line.split(":", 1)
                headers[name.strip().lower()] = value.strip()
        if headers.get("sec-websocket-accept") != self._expected_accept:
            raise RemoteError("relay handshake failed: bad Sec-WebSocket-Accept")

    def _recv_raw(self, deadline):
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise RemoteError("timed out waiting for the relay")
        self.sock.settimeout(remaining)
        try:
            return self.sock.recv(65536)
        except socket.timeout:
            raise RemoteError("timed out waiting for the relay")
        except OSError as err:
            raise RemoteError(f"relay connection error: {err}")

    def _read_exact(self, count, deadline):
        while len(self.buffer) < count:
            chunk = self._recv_raw(deadline)
            if not chunk:
                raise RemoteError("relay closed the connection")
            self.buffer += chunk
        data, self.buffer = self.buffer[:count], self.buffer[count:]
        return data

    def send_frame(self, opcode, payload):
        if isinstance(payload, str):
            payload = payload.encode()
        length = len(payload)
        if length < 126:
            header = bytes([0x80 | opcode, 0x80 | length])
        elif length <= 0xFFFF:
            header = bytes([0x80 | opcode, 0x80 | 126]) + length.to_bytes(2, "big")
        else:
            header = bytes([0x80 | opcode, 0x80 | 127]) + length.to_bytes(8, "big")
        mask = os.urandom(4)
        self.sock.sendall(header + mask + _xor_mask(payload, mask))

    def send_text(self, text):
        self.send_frame(0x1, text)

    def send_json(self, obj):
        self.send_text(json.dumps(obj, separators=(",", ":")))

    def recv_message(self, timeout=None):
        """Return (opcode, payload bytes) for one complete message."""
        deadline = time.monotonic() + (timeout if timeout is not None else self.timeout)
        while True:
            first, second = self._read_exact(2, deadline)
            fin = bool(first & 0x80)
            opcode = first & 0x0F
            masked = bool(second & 0x80)
            length = second & 0x7F
            if length == 126:
                length = int.from_bytes(self._read_exact(2, deadline), "big")
            elif length == 127:
                length = int.from_bytes(self._read_exact(8, deadline), "big")
            if length > MAX_FRAME_BYTES:
                raise RemoteError(f"frame too large from relay: {length} bytes")
            mask = self._read_exact(4, deadline) if masked else None
            payload = self._read_exact(length, deadline) if length else b""
            if mask:
                payload = _xor_mask(payload, mask)
            if opcode == 0x9:  # ping
                self.send_frame(0xA, payload)
                continue
            if opcode == 0xA:  # pong
                continue
            if opcode == 0x8:  # close
                code = int.from_bytes(payload[:2], "big") if len(payload) >= 2 else 1005
                raise RemoteError(f"relay connection closed (code {code})")
            if opcode in (0x1, 0x2):
                if fin:
                    return opcode, payload
                self.fragment_opcode = opcode
                self.fragments = [payload]
                continue
            if opcode == 0x0 and self.fragment_opcode is not None:
                self.fragments.append(payload)
                if sum(len(part) for part in self.fragments) > MAX_FRAME_BYTES:
                    raise RemoteError("message too large from relay")
                if fin:
                    full = b"".join(self.fragments)
                    message_opcode = self.fragment_opcode
                    self.fragment_opcode = None
                    self.fragments = []
                    return message_opcode, full
                continue
            raise RemoteError(f"unexpected websocket opcode {opcode}")

    def recv_json(self, timeout=None):
        _, payload = self.recv_message(timeout=timeout)
        try:
            return json.loads(payload.decode())
        except (UnicodeDecodeError, json.JSONDecodeError):
            raise RemoteError("relay sent a frame that is not JSON")

    def close(self):
        try:
            self.send_frame(0x8, (1000).to_bytes(2, "big"))
        except OSError:
            pass
        try:
            self.sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        try:
            self.sock.close()
        except OSError:
            pass


# --------------------------------------------------------------------------
# Relay crypto (docs/PROTOCOL.md)
# --------------------------------------------------------------------------

def _crypto():
    try:
        from cryptography.hazmat.primitives import hashes, serialization
        from cryptography.hazmat.primitives.asymmetric import ec
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM
        from cryptography.hazmat.primitives.kdf.hkdf import HKDF
    except ImportError:
        raise RemoteError(
            "relay mode needs the cryptography package: pip install cryptography")
    return hashes, serialization, ec, AESGCM, HKDF


def generate_keypair():
    _, serialization, ec, _, _ = _crypto()
    private_key = ec.generate_private_key(ec.SECP256R1())
    public_der = private_key.public_key().public_bytes(
        serialization.Encoding.DER,
        serialization.PublicFormat.SubjectPublicKeyInfo)
    return private_key, public_der


def derive_session_key(private_key, peer_pub_der, phone_pub_der, controller_pub_der):
    """Return (AESGCM object, fingerprint string) per docs/PROTOCOL.md."""
    hashes, serialization, ec, AESGCM, HKDF = _crypto()
    peer_public = serialization.load_der_public_key(peer_pub_der)
    if not isinstance(peer_public, ec.EllipticCurvePublicKey) \
            or not isinstance(peer_public.curve, ec.SECP256R1):
        raise RemoteError("peer sent a public key that is not P-256")
    shared = private_key.exchange(ec.ECDH(), peer_public)
    digest = hashlib.sha256(phone_pub_der + controller_pub_der).digest()
    key = HKDF(
        algorithm=hashes.SHA256(), length=32, salt=digest,
        info=b"kuma-remote-relay-v1").derive(shared)
    fingerprint_hex = digest[:8].hex()
    fingerprint = "-".join(
        fingerprint_hex[i:i + 4] for i in range(0, len(fingerprint_hex), 4))
    return AESGCM(key), fingerprint


def encrypt_json(aesgcm, obj, direction):
    iv = os.urandom(12)
    plaintext = json.dumps(obj, separators=(",", ":")).encode()
    ciphertext = aesgcm.encrypt(iv, plaintext, direction.encode())
    return {
        "type": "enc",
        "iv": base64.b64encode(iv).decode(),
        "data": base64.b64encode(ciphertext).decode(),
    }


def decrypt_json(aesgcm, frame, direction):
    try:
        iv = base64.b64decode(frame["iv"])
        ciphertext = base64.b64decode(frame["data"])
    except (KeyError, ValueError):
        raise RemoteError("malformed encrypted frame from phone")
    try:
        plaintext = aesgcm.decrypt(iv, ciphertext, direction.encode())
    except Exception:
        raise RemoteError("cannot decrypt frame from phone (key mismatch?)")
    return json.loads(plaintext.decode())


# --------------------------------------------------------------------------
# Relay mode
# --------------------------------------------------------------------------

class RelaySession:
    def __init__(self, relay_url, room, label, timeout=30, pair_timeout=120):
        self.label = label
        self.timeout = timeout
        self.pair_timeout = pair_timeout
        self.next_id = 1
        base = relay_url.rstrip("/")
        if base.endswith("/ws"):
            base = base[:-3]
        query = urllib.parse.urlencode({"role": "controller", "room": room})
        self.ws = WebSocketClient(f"{base}/ws?{query}", timeout=timeout)
        self.aesgcm = None
        self.fingerprint = None

    def _wait_for(self, predicate, timeout, what):
        deadline = time.monotonic() + timeout
        while True:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise RemoteError(f"timed out waiting for {what}")
            frame = self.ws.recv_json(timeout=remaining)
            frame_type = frame.get("type")
            if frame_type == "error":
                raise RemoteError(f"relay error: {frame.get('error', 'unknown')}")
            if frame_type == "peer-left":
                raise RemoteError("phone left the room")
            result = predicate(frame)
            if result is not None:
                return result

    def connect_and_pair(self):
        # Wait until the phone is in the room, then start the hello exchange.
        print("waiting for the phone in the room...", file=sys.stderr)
        self._wait_for(
            lambda frame: frame if frame.get("type") == "peer-joined"
            and frame.get("role") == "phone" else None,
            self.timeout, "the phone to join the room")
        private_key, controller_pub = generate_keypair()
        self.ws.send_json({
            "type": "hello", "role": "controller",
            "pub": base64.b64encode(controller_pub).decode(),
            "label": self.label,
        })
        hello = self._wait_for(
            lambda frame: frame if frame.get("type") == "hello"
            and frame.get("role") == "phone" else None,
            self.timeout, "the phone hello")
        try:
            phone_pub = base64.b64decode(hello["pub"])
        except (KeyError, ValueError):
            raise RemoteError("phone hello has no valid public key")
        self.aesgcm, self.fingerprint = derive_session_key(
            private_key, phone_pub, phone_pub, controller_pub)
        print(f"session fingerprint: {self.fingerprint}", file=sys.stderr)
        print("compare it with the fingerprint on the phone, "
              "then approve the pairing there", file=sys.stderr)
        self.ws.send_json(encrypt_json(
            self.aesgcm, {"type": "pair-request", "label": self.label},
            "controller->phone"))

        def check_pair(frame):
            if frame.get("type") != "enc":
                return None
            message = decrypt_json(self.aesgcm, frame, "phone->controller")
            if message.get("type") in ("pair-approved", "pair-denied"):
                return message
            return None

        answer = self._wait_for(
            check_pair, self.pair_timeout, "pairing approval on the phone")
        if answer["type"] == "pair-denied":
            raise RemoteError("pairing denied on the phone")

    def request(self, method, path, body=None, timeout=None):
        request_id = self.next_id
        self.next_id += 1
        message = {"type": "request", "id": request_id,
                   "method": method, "path": path}
        if body is not None:
            message["body"] = body
        self.ws.send_json(encrypt_json(self.aesgcm, message, "controller->phone"))

        def check_response(frame):
            if frame.get("type") != "enc":
                return None
            response = decrypt_json(self.aesgcm, frame, "phone->controller")
            if response.get("type") == "response" and response.get("id") == request_id:
                return response
            return None

        response = self._wait_for(
            check_response, timeout or self.timeout, f"response to {path}")
        status = int(response.get("status", 0))
        content_type = response.get("contentType", "")
        if "bodyBase64" in response:
            return status, content_type, base64.b64decode(response["bodyBase64"])
        body_value = response.get("body")
        if isinstance(body_value, (dict, list)):
            return status, content_type, json.dumps(body_value).encode()
        if body_value is None:
            return status, content_type, b""
        return status, content_type, str(body_value).encode()

    def close(self):
        self.ws.close()


def run_relay(args):
    if args.command in ("pair", "files", "get"):
        raise RemoteError(
            f"{args.command} is not available over relay; "
            "use direct mode for it")
    room = args.room or os.environ.get("KUMA_REMOTE_ROOM")
    if not room:
        raise RemoteError("relay mode needs --room CODE (the code shown on the phone)")
    label = args.label or socket.gethostname()
    session = RelaySession(args.relay, room, label,
                           timeout=args.timeout, pair_timeout=args.pair_timeout)
    try:
        session.connect_and_pair()
        method, path, body = build_request(args.command, args)
        status, content_type, body_bytes = session.request(method, path, body)
        return handle_response(args.command, args, status, content_type, body_bytes)
    finally:
        session.close()


# --------------------------------------------------------------------------
# CLI
# --------------------------------------------------------------------------

def parse_args(argv):
    parser = argparse.ArgumentParser(
        prog="kuma_remote.py",
        description="Control a phone running Kuma Remote, directly on a "
                    "private network or through an encrypted relay session.")
    parser.add_argument("--host", help="phone host for direct mode "
                        "(or KUMA_REMOTE_HOST); no default")
    parser.add_argument("--port", type=int, help="phone port (default 8765)")
    parser.add_argument("--relay", help="relay base URL, for example "
                        "ws://relay-host:8787 or wss://relay-host:8787 "
                        "(or KUMA_REMOTE_RELAY)")
    parser.add_argument("--room", help="room code shown on the phone "
                        "(or KUMA_REMOTE_ROOM)")
    parser.add_argument("--label", help="label shown on the phone when pairing "
                        "(default: this machine hostname)")
    parser.add_argument("--token-file", help="direct mode token file "
                        "(default KUMA_REMOTE_TOKEN_FILE or "
                        "~/.config/kuma-remote/token)")
    parser.add_argument("--timeout", type=float, default=30,
                        help="seconds to wait for a response (default 30)")
    parser.add_argument("--pair-timeout", type=float, default=120,
                        help="seconds to wait for pairing approval (default 120)")
    sub = parser.add_subparsers(dest="command", required=True)

    sub.add_parser("pair", help="direct mode: request pairing, save the token")
    sub.add_parser("status", help="phone status as JSON")
    shot = sub.add_parser("shot", help="save a screenshot JPEG")
    shot.add_argument("out", nargs="?", help="output file (default kuma-shot.jpg)")
    shot.add_argument("--quality", type=int, default=85)
    tap = sub.add_parser("tap", help="tap at normalized coordinates 0..1")
    tap.add_argument("x", type=float)
    tap.add_argument("y", type=float)
    longpress = sub.add_parser("longpress", help="long press at x y")
    longpress.add_argument("x", type=float)
    longpress.add_argument("y", type=float)
    longpress.add_argument("--duration", type=int, default=600,
                           help="milliseconds (default 600)")
    swipe = sub.add_parser("swipe", help="swipe from x1 y1 to x2 y2")
    swipe.add_argument("x1", type=float)
    swipe.add_argument("y1", type=float)
    swipe.add_argument("x2", type=float)
    swipe.add_argument("y2", type=float)
    swipe.add_argument("--duration", type=int, default=300,
                       help="milliseconds (default 300)")
    key = sub.add_parser("key", help="system key: back, home, recents, "
                         "notifications, lock, wake, enter")
    key.add_argument("action")
    text = sub.add_parser("text", help="type text into the focused field")
    text.add_argument("text")
    text.add_argument("--append", action="store_true",
                      help="append instead of replacing")
    sub.add_parser("apps", help="list launchable apps")
    launch = sub.add_parser("launch", help="launch an app by package name")
    launch.add_argument("package")
    files = sub.add_parser("files", help="direct mode: list files on the phone")
    files.add_argument("path", nargs="?", default="/storage/emulated/0")
    get = sub.add_parser("get", help="direct mode: download a file from the phone")
    get.add_argument("path")
    get.add_argument("out", nargs="?")
    return parser.parse_args(argv)


def main(argv=None):
    args = parse_args(argv)
    args.relay = args.relay or os.environ.get("KUMA_REMOTE_RELAY")
    try:
        if args.relay:
            return run_relay(args)
        return run_direct(args)
    except RemoteError as err:
        emit({"ok": False, "error": str(err)})
        return 1


if __name__ == "__main__":
    sys.exit(main())
