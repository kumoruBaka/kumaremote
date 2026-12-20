<p align="center">
  <img src="docs/banner.jpg" alt="Kuma Remote. Let your AI agent use your phone." width="100%" />
</p>

<h1 align="center">Kuma Remote</h1>

<p align="center">
  An Android app that lets your own AI agent use your own phone,<br />
  with your permission. It can look at the screen, tap, type, and open
  apps for you.
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue.svg" alt="License: MIT" /></a>
  <img src="https://img.shields.io/badge/platform-Android-3ddc84.svg" alt="Platform: Android" />
  <img src="https://img.shields.io/badge/works%20over-Tailscale-242424.svg" alt="Works over Tailscale" />
</p>

## See it work

An agent using a phone through Kuma Remote: it opens Settings, searches
for "battery", and opens the result. Every tap went through the app, and
the owner approved the connection first. The recording is sped up 2x.

[Watch the demo video](docs/demo.mp4)

| Opens Settings | Searches | Opens the result |
| --- | --- | --- |
| ![Settings opened by the agent](docs/demo-1-settings.jpg) | ![Searching for battery](docs/demo-2-search.jpg) | ![Battery page](docs/demo-3-result.jpg) |

## How it works

1. **Install the app** on your phone and turn on its accessibility
   service. That is what lets it tap and type for the agent.
2. **Connect over Tailscale.** Tailscale is a free app that links your
   phone and computer into a private network, so nothing is open to the
   public internet.
3. **Approve on your phone.** When your agent wants to connect, your
   phone asks you first. Nothing happens until you tap Approve.

After that, your agent can take screenshots, tap, swipe, type, and open
apps. You can disconnect at any time.

## For AI agents

The easiest setup is to let your agent install it. Copy this prompt to
your agent:

<details>
<summary>Copy-paste install prompt for your agent</summary>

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

</details>

The full install guide is in [docs/AGENT-INSTALL.md](docs/AGENT-INSTALL.md),
and [skills/kuma-remote/SKILL.md](skills/kuma-remote/SKILL.md) teaches an
agent the day-to-day job: how to connect, how approval works, and the
safety rules. The skill grants nothing by itself. You still install the
app and approve each connection.

## Two ways to connect

| | Direct | Relay |
| --- | --- | --- |
| How | Agent talks straight to your phone over Tailscale | Both sides meet at a small relay you run yourself |
| Approval | Once per device | Every session |
| Good for | Everyday use | When a middle machine is easier to reach |

Most people want direct. Relay exists for setups where the phone should
not listen for connections at all. Details in
[docs/TECHNICAL.md](docs/TECHNICAL.md).

## Safety, in plain words

- This is for **your own phone**, with an agent you trust. Nothing here
  helps anyone control a phone they do not own.
- **You approve every new connection** on the phone itself.
- You can **disconnect at any time**, and turning off the accessibility
  service stops control completely.
- Traffic stays inside your private Tailscale network, and relay mode
  adds end-to-end encryption on top.
- File access is off unless you turn it on in the app.
- An agent can still tap the wrong button. Keep an eye on payments,
  deletions, and anything you cannot undo.

The full model is in [SECURITY.md](SECURITY.md).

## The app

It follows stock Android, light and dark, with a Settings-style layout.

<p align="center">
  <img src="docs/app-ui.png" alt="App in light theme" width="220" />
  <img src="docs/app-ui-dark.png" alt="App in dark theme" width="220" />
</p>

## Status

Tested on an Android 14 emulator and on a real phone over Tailscale:
approval, screenshots, taps, typing, and opening apps all work. The live
video stream in this build is not tested yet. More detail in
[docs/TECHNICAL.md](docs/TECHNICAL.md).

## Docs

- [Technical notes](docs/TECHNICAL.md): build steps, full API, limits
- [Agent install guide](docs/AGENT-INSTALL.md) and
  [agent skill](skills/kuma-remote/SKILL.md)
- [Relay protocol](docs/PROTOCOL.md) ·
  [Security](SECURITY.md) ·
  [Roadmap](docs/ROADMAP.md) ·
  [Contributing](CONTRIBUTING.md)

## License

MIT. See [LICENSE](LICENSE).
