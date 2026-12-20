# Relay protocol (prototype v1)

This document is the contract between the Android app, the relay server, and
the Python controller. It describes relay mode only. Direct mode stays plain
HTTP on the owner's Tailscale network, as before.

Relay mode is not WebRTC. The phone dials out to a relay the owner runs, the
controller dials the same relay, and the relay forwards frames between the
two. Commands and screenshots are encrypted end to end, so the relay can route
traffic without reading it. Direct peer-to-peer transport is roadmap work.

## Joining a room

Both sides open a WebSocket to the relay:

```
ws://relay-host:8787/ws?role=phone&room=CODE
ws://relay-host:8787/ws?role=controller&room=CODE
```

`CODE` is a room code the phone shows on screen (8 characters, letters and
digits, generated per session). The controller operator types the same code.
A room holds at most one phone and one controller. A second join with a role
that is already present is rejected.

The relay sends small plaintext control frames of its own:

- `{"type":"peer-joined","role":"controller"}` when the other side arrives.
  Both sides get one: the side that was waiting learns the newcomer's role,
  and the newcomer learns the role that was already there. Either join order
  works.
- `{"type":"peer-left","role":"controller"}` when it disconnects
- `{"type":"error","error":"..."}` before closing a rejected connection

A frame sent while the peer is absent gets
`{"type":"error","error":"peer not connected"}` back and the connection
stays open.

Everything else is forwarded verbatim to the other peer. The relay does not
parse forwarded frames beyond size limits.

Use `wss://` when the relay is reachable from the internet. The relay server
can terminate TLS itself when given a certificate and key, or sit behind a
reverse proxy that does. Plain `ws://` is for local testing and private
networks. Even over plain `ws://`, command payloads stay encrypted, but room
codes, public keys, timing, and frame sizes are visible on the path.

## Key exchange

Each side generates a fresh P-256 key pair per session. Public keys travel as
base64-encoded SubjectPublicKeyInfo DER.

Controller first, once the phone is present:

```json
{"type":"hello","role":"controller","pub":"<base64 spki>","label":"my laptop"}
```

Phone replies:

```json
{"type":"hello","role":"phone","pub":"<base64 spki>"}
```

Both sides run ECDH, then HKDF-SHA256 over the shared secret with:

- salt: SHA-256(phone public key bytes || controller public key bytes)
- info: `kuma-remote-relay-v1`
- output: 32 bytes, used as an AES-256-GCM key

The session fingerprint is the first 8 bytes of
SHA-256(phone public key bytes || controller public key bytes), shown as hex
in groups of four characters separated by hyphens, like `ab12-cd34-ef56-7890`. The phone shows it in the pairing prompt and
the controller prints it. If a relay or a network attacker swaps a public
key, the two fingerprints differ. Comparing them is the only defence against
an active man in the middle, so the docs tell users to do it.

## Encrypted frames

After the hello exchange, every application message is one JSON text frame:

```json
{"type":"enc","iv":"<base64, 12 bytes>","data":"<base64 ciphertext and tag>"}
```

The plaintext is UTF-8 JSON. AES-GCM additional data is the direction string:
`controller->phone` for frames the controller sends, `phone->controller` for
frames the phone sends. A frame replayed back at its sender fails to decrypt.

## Pairing approval

The first encrypted message from the controller is:

```json
{"type":"pair-request","label":"my laptop"}
```

The phone asks its owner to approve, showing the label and the session
fingerprint. Approval happens on the phone, in the app or from its
notification. The phone answers with one of:

```json
{"type":"pair-approved"}
{"type":"pair-denied"}
```

No command runs before approval. Keys are per session, so approval does not
carry over to the next connection. That is deliberate for the prototype:
every relay session needs a tap on the phone. Persistent device identity is
roadmap work.

The phone gives the owner 90 seconds to decide. A denial, a timeout, or a
dropped connection ends the session, and the phone shows a fresh room code
for the next one. If the controller disconnects after approval, the phone
stays in the room with the same code and waits for the next controller,
which still needs fresh keys and a fresh approval.

## Commands

After approval the controller sends requests that mirror the direct HTTP API:

```json
{"type":"request","id":1,"method":"POST","path":"/api/tap","body":{"x":0.5,"y":0.5}}
{"type":"request","id":2,"method":"GET","path":"/api/shot.jpg?quality=80"}
```

The phone runs the same command dispatcher as direct mode and replies:

```json
{"type":"response","id":1,"status":200,"contentType":"application/json","body":{"ok":true}}
{"type":"response","id":2,"status":200,"contentType":"image/jpeg","bodyBase64":"..."}
```

JSON responses use `body`. Binary responses use `bodyBase64`. Request ids
must increase within a session. The phone rejects a repeated or lower id,
which blocks replay of a captured command frame inside the same session.

`/api/stream.mjpg` and `/api/pair` are not available over relay. Streaming
needs a real media path, and relay pairing replaces token pairing. The
phone dispatcher answers file requests over relay with an 8 MB response cap,
but the Python CLI does not expose file commands in relay mode yet.

## What the relay can see

Room codes, both IP addresses, connection times, public keys, frame sizes,
and frame timing. It cannot see commands, screenshots, file contents, or
labels, because those only travel inside encrypted frames after the hello
exchange. The controller label in the plaintext hello is the one exception,
so keep it boring.

## Limits of this prototype

- No persistent identity. A new session means new keys and a new approval tap.
- Fingerprint comparison is manual. Skip it and a hostile relay could man in
  the middle the key exchange, although it still needs the owner to approve
  the pairing prompt on the phone.
- The room code is a bearer secret for joining. Anyone with the code can try
  to pair, which is why approval on the phone is not optional.
- One controller per phone at a time.
