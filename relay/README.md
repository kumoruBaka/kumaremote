# Kuma Remote relay

A small relay server for Kuma Remote. The phone dials out to the relay, the
controller dials the same relay, and the relay forwards frames between the
two. Commands and screenshots are encrypted end to end between the phone and
the controller, so the relay routes traffic without reading it. The full
protocol is in `../docs/PROTOCOL.md`.

Node.js 18 or newer. No external dependencies: the WebSocket server is
implemented in `server.js` on top of the Node standard library.

## Run

```sh
node server.js
# or
npm start
```

Both sides then connect to `ws://relay-host:8787/ws?role=phone&room=CODE`
and `ws://relay-host:8787/ws?role=controller&room=CODE`. A room holds at
most one phone and one controller.

## Configuration

Environment variables:

| Variable | Default | Meaning |
| --- | --- | --- |
| `PORT` | `8787` | Listen port. `0` picks a free port. |
| `HOST` | `0.0.0.0` | Listen address. |
| `RELAY_TLS_CERT` | unset | TLS certificate file. Set together with the key to serve `wss://`. |
| `RELAY_TLS_KEY` | unset | TLS private key file. |
| `RELAY_MAX_CONNECTIONS` | `200` | Maximum simultaneous connections. |
| `RELAY_IDLE_TIMEOUT_MS` | `90000` | Close a connection that sends nothing (not even a pong) for this long. |
| `RELAY_PING_INTERVAL_MS` | `30000` | How often the relay pings each connection. |
| `RELAY_LOG_FRAMES` | unset | Set to `1` to log the size of every forwarded frame. |

## ws or wss

The setup this project recommends is a relay inside your tailnet. Run it
on a laptop or a small VPS that is already on Tailscale, and bind it to
that machine's Tailscale address:

```sh
HOST=100.x.y.z node server.js
```

The phone and the controller then connect to `ws://100.x.y.z:8787`. Plain
ws is fine there. The tailnet connection is encrypted, and command
payloads carry their own end-to-end encryption. Binding to the Tailscale
address also keeps the relay off your LAN and off the public internet.

Use `wss://` when the relay is reachable from the internet. Either give the
relay a certificate and key with `RELAY_TLS_CERT` and `RELAY_TLS_KEY`, or put
it behind a reverse proxy that terminates TLS.

Even over plain `ws://`, command payloads stay encrypted. What is still
visible on the path is the room code, both public keys, the controller label
in its hello frame, frame sizes, and timing. The room code is a bearer
secret for joining a room, so treat it like one.

## What the relay can and cannot see

The relay can see room codes, IP addresses, connection times, public keys,
frame sizes, and frame timing. It cannot see commands, screenshots, or file
contents. Those only travel inside encrypted frames after the key exchange.

Logs contain metadata only: join and leave events with room and role, and
optionally forwarded frame sizes. Frame contents are never logged.

## Limits

- One phone and one controller per room. A second join with a role that is
  already present is rejected with an error frame.
- Frames and reassembled messages are capped at 8 MB.
- Idle connections are closed after `RELAY_IDLE_TIMEOUT_MS`.

## Tests

```sh
npm test
```
