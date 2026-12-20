# Kuma Remote controller (Python)

`kuma_remote.py` controls a phone running Kuma Remote. It has two modes.
Output is one compact JSON object on stdout, so scripts and AI agents can
parse it. Progress messages and the relay fingerprint go to stderr.

## Direct mode

Plain HTTP to the phone on your own private network, for example Tailscale.
Pair once, approve on the phone, then run commands. Direct mode needs only
the Python standard library.

```sh
python3 kuma_remote.py --host 100.x.y.z pair
python3 kuma_remote.py --host 100.x.y.z status
python3 kuma_remote.py --host 100.x.y.z shot out.jpg
python3 kuma_remote.py --host 100.x.y.z tap 0.5 0.5
python3 kuma_remote.py --host 100.x.y.z swipe 0.5 0.8 0.5 0.3
python3 kuma_remote.py --host 100.x.y.z key back
python3 kuma_remote.py --host 100.x.y.z text "hello"
python3 kuma_remote.py --host 100.x.y.z apps
python3 kuma_remote.py --host 100.x.y.z launch com.example.app
python3 kuma_remote.py --host 100.x.y.z files /storage/emulated/0
python3 kuma_remote.py --host 100.x.y.z get /storage/emulated/0/notes.txt
```

The host can also come from `KUMA_REMOTE_HOST`. There is no default host.
The port defaults to 8765 and can be set with `--port` or
`KUMA_REMOTE_PORT`. The pairing token is stored in
`KUMA_REMOTE_TOKEN_FILE` or `~/.config/kuma-remote/token`, written with
mode 600 and never printed.

Coordinates are normalized to 0..1. `shot` and `get` save a file and print
its path and size as JSON.

## Relay mode

Goes through a relay server (see `../relay`). Commands are encrypted end to
end, and the phone asks its owner to approve every session. Relay mode needs
the `cryptography` package:

```sh
pip install -r requirements.txt
python3 kuma_remote.py --relay ws://relay-host:8787 --room CODE status
python3 kuma_remote.py --relay wss://relay-host:8787 --room CODE shot out.jpg
python3 kuma_remote.py --relay wss://relay-host:8787 --room CODE tap 0.5 0.5
```

`CODE` is the room code shown on the phone. It can also come from
`KUMA_REMOTE_ROOM`, and the relay URL from `KUMA_REMOTE_RELAY`. The label
shown on the phone defaults to this machine hostname; set it with `--label`.
Keep it boring: the label also travels in the plaintext hello frame, so the
relay can see it.

Before the pairing request, the client prints the session fingerprint to
stderr. Compare it with the fingerprint in the pairing prompt on the phone.
If they differ, do not approve. That comparison is the only defence against
a hostile relay swapping public keys.

Relay mode supports `status`, `shot`, `tap`, `longpress`, `swipe`, `key`,
`text`, `apps`, and `launch`. `pair`, `files`, and `get` are direct mode
only. Use `wss://` when the relay is reachable from the internet.

## Tests

The integration test starts the real relay, connects a fake phone that
implements the full protocol, and drives it with this client:

```sh
python3 -m unittest discover -s tests -v
```
