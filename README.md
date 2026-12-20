<p align="center">
  <img src="docs/banner.jpg" alt="Kuma Remote. Let your AI agent use your phone." width="100%" />
</p>

<h1 align="center">Kuma Remote</h1>

<p align="center">
  Let an AI agent, a script, or you from another machine control your own
  Android phone.<br />
  Screenshot, tap, swipe, type, launch apps, pull files. No USB cable,
  no third-party cloud in the middle.
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue.svg" alt="License: MIT" /></a>
  <img src="https://img.shields.io/badge/platform-Android-3ddc84.svg" alt="Platform: Android" />
  <img src="https://img.shields.io/badge/client-Python-3776ab.svg" alt="Client: Python" />
  <img src="https://img.shields.io/badge/transport-Tailscale-242424.svg" alt="Transport: Tailscale" />
</p>

<p align="center">
  <a href="#for-ai-agents">For AI agents</a> ·
  <a href="#demo">Demo</a> ·
  <a href="#how-it-works">How it works</a> ·
  <a href="#quickstart">Quickstart</a> ·
  <a href="#api">API</a> ·
  <a href="#security-and-honest-limits">Security</a> ·
  <a href="#status">Status</a> ·
  <a href="#roadmap">Roadmap</a>
</p>

I built this because my phone sits on my desk and my agent runs somewhere
else. The usual options were ADB over a cable that kept getting unplugged,
or some remote-control service that wanted my screen on their servers. This
is the third option: a small app on the phone, a small client wherever the
agent runs, and a network path I control.

## For AI agents

This project exists so an agent can drive a phone its owner handed over.
The install can work the same way. Give your agent this prompt and it
sets Kuma Remote up itself, stopping at the steps only you can do:

```text
Install Kuma Remote so you can control my Android phone, with my
permission. Clone https://github.com/kumoruBaka/kumaremote.git and read
skills/kuma-remote/SKILL.md and SECURITY.md first. Build the app with
android/build.sh (needs a JDK and the Android SDK command-line tools),
install the APK with adb if you can see my phone, otherwise hand me the
APK. Then stop and ask me to allow restricted settings, enable the
"Kuma Remote Control" accessibility service, and log in to Tailscale.
Set up the Python client in client/, connect in direct mode over my
tailnet, show me the pairing fingerprint, and wait for me to approve it
on the phone. Verify with status and a screenshot before claiming it
works. Only ever control my phone, ask me before payments, deletions,
or anything hard to undo, never log in to my accounts, and stop if the
screen does not match what you expected.
```

The full version, with relay mode and the complete safety rules, is in
[docs/AGENT-INSTALL.md](docs/AGENT-INSTALL.md).
[skills/kuma-remote/SKILL.md](skills/kuma-remote/SKILL.md) is the
portable agent skill for the day-to-day job: how to connect, how pairing
approval works, the screenshot, act, screenshot loop, and the safety
rules around payments, logins, and private screens. Point your agent
framework at that folder, or paste the file into its instructions. The
skill assumes the owner installed the app and approves each pairing. It
does not grant access by itself.

## Demo

An agent driving the Android 14 emulator through relay mode: approve the
pairing on the phone, open Settings, search for "battery", open the result.
Every tap and screenshot went through the encrypted relay channel. The
recording is sped up 2x.

[docs/demo.mp4](docs/demo.mp4)

| Settings | Search | Result |
| --- | --- | --- |
| ![Settings opened by the agent](docs/demo-1-settings.jpg) | ![Searching for battery](docs/demo-2-search.jpg) | ![Battery page](docs/demo-3-result.jpg) |

The app itself follows stock Android. It uses the system DayNight theme and
dynamic color where the phone offers it, with a Settings-style layout.

| Light | Dark |
| --- | --- |
| ![App in light theme](docs/app-ui.png) | ![App in dark theme](docs/app-ui-dark.png) |

## How it works

Tailscale is the recommended transport for both modes. Put the phone, the
controller, and the relay if you use one, on the same tailnet. Nothing has
to be reachable from the public internet, and you do not need a tunnel
service or a hosted relay to get started.

```mermaid
flowchart LR
    A[AI agent] --> C[Python client]
    C -->|direct: HTTP in the tailnet| P[Kuma Remote app]
    C -->|relay: encrypted frames| R[Relay you host]
    R -->|phone dials out| P
    P --> S[Accessibility gestures<br/>and screenshots]
```

| | Direct mode | Relay mode |
| --- | --- | --- |
| Path | Controller to phone, inside your tailnet | Both sides dial out to a relay you host |
| Phone listens | Yes, port 8765, tailnet and loopback only | No, the phone connects out |
| Approval | Once per controller, then a token | Every session, with a fingerprint to compare |
| Encryption | The Tailscale tunnel | End to end on top of the transport |
| Stream | MJPEG from the built-in web panel | Not yet |
| Best for | Daily use on your own tailnet | Reaching the phone through a middle machine |

Direct mode is the simple one. The app listens on port 8765 and only
answers connections from your tailnet or loopback. You approve each new
controller on the phone, it gets a token, and after that the client talks
plain HTTP inside the Tailscale tunnel. This is the mode I use daily.

Relay mode adds a small server you host yourself. The phone dials out to
the relay, the controller dials the same relay, and the relay forwards
frames between them. Run the relay on any machine in your tailnet, a
laptop or a small VPS, bound to its Tailscale address. The phone then
connects to an address like ws://100.x.y.z:8787. Plain ws is fine on that
path because the tailnet connection is already encrypted, and the relay
payloads carry their own end-to-end encryption on top. Commands and
screenshots stay unreadable to the relay either way. Every session needs
an approval tap on the phone, with a fingerprint to compare. The room
code, the approval, and the encryption all still apply over Tailscale.

A relay on the public internet also works. Use wss there, with a real
certificate, so the room code and connection metadata are not visible on
the path. I do not run a public relay for this project, and you do not
need one. Relay mode is a working prototype, not WebRTC. Direct
peer-to-peer transport is on the roadmap.

## What the controller can do

- Take a screenshot (JPEG, adjustable quality)
- Tap, long-press, swipe, with coordinates normalized to 0..1 so scripts
  survive different screen sizes
- Press back, home, recents, notifications, quick settings, lock, wake
- Type text into the focused field
- List launchable apps and launch one by package name
- List and download files from shared storage, if you turn that permission
  on in the app (it is off by default)
- Watch an MJPEG stream in direct mode, from the built-in web panel or any
  client that can read multipart JPEG

The agent loop is simple: screenshot, decide where to tap, tap, screenshot
again to check. The Python client in client/ wraps all of it.

## Quickstart

You need a JDK and the Android SDK command-line tools to build the app.
There is no Gradle. The build script calls aapt2, javac, d8, zipalign, and
apksigner directly.

```sh
cd android
./build.sh
adb install -r build/kuma-remote.apk
```

The first build generates a local debug keystore. For a build you plan to
keep, point KUMA_KEYSTORE, KUMA_KEYSTORE_PASS, and KUMA_KEY_ALIAS at your
own keystore instead.

Testing next to an installed copy signed with a different key? Build a
side-by-side variant with its own application id, label, and direct port:

```sh
KUMA_APP_ID=id.kumadigital.kumaremote.oss \
KUMA_APP_LABEL="Kuma Remote OSS" KUMA_DIRECT_PORT=8766 ./build.sh
```

On the phone:

1. Open Kuma Remote and enable the accessibility service. Android blocks
   this for sideloaded apps until you allow restricted settings: long-press
   the app icon, App info, the three-dot menu, Allow restricted settings.
   Then enable "Kuma Remote Control" under Accessibility.
2. Allow background running when the app asks, if your phone is aggressive
   about killing background apps.
3. Start the server. Approve the screen capture prompt if you want the
   stream. Screenshots work without it.

Direct mode from your computer, with Tailscale running on both ends:

```sh
cd client
export KUMA_REMOTE_HOST=100.x.y.z   # your phone's Tailscale address
python3 kuma_remote.py pair        # approve the prompt on the phone
python3 kuma_remote.py status
python3 kuma_remote.py shot screen.jpg
python3 kuma_remote.py tap 0.5 0.5
```

Relay mode, with the relay on a machine in your tailnet. Bind it to that
machine's Tailscale address so it is not reachable from anywhere else:

```sh
cd relay
HOST=100.x.y.z node server.js      # that machine's Tailscale address
```

In the app, enter ws://100.x.y.z:8787 as the relay address, note the room
code it shows, and tap Connect. Then, from the controller:

```sh
cd client
pip install -r requirements.txt
python3 kuma_remote.py --relay ws://100.x.y.z:8787 --room CODE status
```

The client prints a session fingerprint. The phone shows the same
fingerprint in its approval prompt. Check they match, approve on the phone,
and the command runs. One CLI run is one session, so each command asks for
approval again. Scripts that need a longer session can import RelaySession
from client/kuma_remote.py and hold the connection open.

## API

Direct mode is HTTP with a bearer token. Relay mode sends the same requests
inside the encrypted channel. Coordinates are normalized 0..1.

| Request | What it does |
| --- | --- |
| POST /api/pair | Ask for approval, get a token (direct mode only) |
| GET /api/status | Server, accessibility, stream, and pairing state |
| GET /api/shot.jpg?quality=80 | Screenshot as JPEG |
| GET /api/stream.mjpg | MJPEG stream (direct mode only) |
| POST /api/tap {"x":0.5,"y":0.5} | Tap |
| POST /api/longpress {"x":0.5,"y":0.5,"duration":600} | Long-press |
| POST /api/swipe {"x1":0.5,"y1":0.8,"x2":0.5,"y2":0.3,"duration":300} | Swipe |
| POST /api/key {"action":"back"} | back, home, recents, notifications, quicksettings, lock, wake, enter |
| POST /api/text {"text":"hello"} | Type into the focused field |
| GET /api/apps | Launchable apps |
| POST /api/launch {"package":"com.example.app"} | Launch an app |
| GET /api/files?path=/storage/emulated/0/Download | List files (opt-in permission) |
| GET /api/file?path=... | Download a file (opt-in permission) |

The relay protocol, including the key exchange and what the relay can see,
is documented in [docs/PROTOCOL.md](docs/PROTOCOL.md).

## Security and honest limits

Pairing is the whole security model, so read [SECURITY.md](SECURITY.md)
before exposing anything. The short version: direct mode only answers your
tailnet, relay mode encrypts end to end and needs an approval tap per
session, and all-files access stays off unless you turn it on.

Things that will bite you:

- Android asks for screen capture consent again after every restart or
  force-stop. The stream needs it. Screenshots and control do not.
- Sideloaded builds need the restricted-settings dance before accessibility
  can be enabled. That is Android being careful, and it is right to be.
- An AI controller will eventually tap the wrong button. Keep a human
  around for payments, deletions, and anything you cannot undo.
- Relay mode has no persistent identity yet. New session, new keys, new
  approval tap. The fingerprint check is manual. Both are on the roadmap.
- One controller at a time in relay mode.

## Status

Direct mode runs on my own phone every day. Relay mode has been tested end
to end on an Android 14 emulator: pairing approval with matching
fingerprints, status, app launch, taps, text input, and screenshots, all
through a self-hosted relay. The relay and client also have automated tests
that run a fake phone against the real controller and check that command
plaintext never appears on the wire.

A full relay task has also run on a physical phone, with the relay on a
laptop in the same tailnet, reached at its Tailscale address
(ws://100.x.y.z:8787): pairing approval on the phone, status, home key,
app launch, and a screenshot, all in one short session. Pairing and status
have also gone through a public wss relay, but a full-size screenshot over
that temporary free tunnel timed out. That is part of why the recommended
setup keeps the relay inside the tailnet instead.

Not tested yet: the MJPEG stream in this build. The stream code carried
over from the version I use daily, but this exact build has only been
checked for screenshots.

## Roadmap

Direct peer-to-peer transport with WebRTC and a TURN fallback, persistent
device identity, QR pairing, streaming over relay, and proper releases.
Details in [docs/ROADMAP.md](docs/ROADMAP.md).

## License

MIT. See [LICENSE](LICENSE).
