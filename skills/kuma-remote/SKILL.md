---
name: kuma-remote
description: Control the owner's own Android phone through Kuma Remote over Tailscale, directly or through a self-hosted relay. Screenshot, tap, swipe, type, launch apps, and verify each step from the screen. Use only on a phone whose owner has installed the app and approved the pairing.
---

# Kuma Remote

This skill is for an AI agent driving its owner's phone. The owner installs
the app, enables accessibility, and approves pairing on the phone. After
that the agent can see the screen and act on it, one verified step at a
time.

Only use this on a phone the owner controls and has given you permission
to operate. If you are not sure the phone belongs to the owner, or the
owner has not approved the session, stop and ask.

## Before you connect

- The Kuma Remote app is installed on the phone and its accessibility
  service is enabled. Sideloaded builds first need restricted settings
  allowed: long-press the app icon, App info, three-dot menu, Allow
  restricted settings. Then enable the service under Accessibility.
- Tailscale is the main transport. The phone, the machine you run on, and
  the relay if you use one should all be on the same tailnet.
- Pick a mode. Direct mode talks to the app on the phone over the tailnet
  and suits daily use. Relay mode goes through a relay server the owner
  hosts, usually on a laptop or small VPS in the same tailnet, bound to
  its Tailscale address. Relay payloads are encrypted end to end, and each
  session needs a fresh approval on the phone.
- The Python client lives in client/kuma_remote.py in the Kuma Remote
  repository. Relay mode needs the cryptography package
  (pip install -r client/requirements.txt). Direct mode uses only the
  standard library.

## Connect

Direct mode, with the phone's Tailscale address:

```sh
export KUMA_REMOTE_HOST=100.x.y.z
python3 client/kuma_remote.py pair     # owner approves on the phone
python3 client/kuma_remote.py status
```

Pairing issues a token the client saves. Later commands reuse it. The
owner can revoke every token from inside the app.

Relay mode, with the relay running inside the tailnet:

```sh
python3 client/kuma_remote.py --relay ws://100.x.y.z:8787 --room CODE status
```

The owner reads the room code from the app and connects the phone to the
relay first. Plain ws is fine inside the tailnet because that connection
is already encrypted. Use wss if a relay is ever reachable from the
internet.

One CLI run in relay mode is one session, so each command asks for
approval again. For a task with several steps, import RelaySession from
client/kuma_remote.py, call connect_and_pair once, then send requests
through session.request(method, path, body). That keeps one approval for
the whole task.

## Pairing and approval

Approval belongs to the owner, on the phone. Never approve a session
yourself, and never ask the owner to approve a request you did not start
or cannot explain.

In relay mode the client prints a session fingerprint before the approval
prompt appears. Tell the owner that fingerprint and ask them to check it
matches the one on the phone before approving. If the fingerprints differ,
the owner should deny the request and you should stop and report it. A
mismatch can mean something is interfering with the key exchange.

The room code is a bearer secret for joining a room. Treat it like a
password for the session. Do not put it in public logs, commits, or
messages to anyone but the owner.

## The working loop

Drive the phone the way you would want a careful human to. Look first,
act once, look again.

1. Run status. Confirm accessibility is on, note the screen size, the
   foreground app, and whether the screen is on. Wake it with
   key wake if needed, and ask the owner if the phone is locked.
2. Take a screenshot and actually look at it before deciding anything.
3. Choose one action. Coordinates are normalized to 0..1 across the
   current screen, so x=0.5, y=0.5 is the center on any phone. Tap the
   center of the target, not its edge.
4. Screenshot again and confirm the screen changed the way you expected.
   If it did not, do not repeat the same tap harder. Re-read the screen,
   consider that the layout may have shifted, and adjust or stop.
5. Repeat until the task is done, then report what you did and what the
   final screen shows.

Commands, same in both modes unless noted:

```sh
python3 client/kuma_remote.py shot screen.jpg
python3 client/kuma_remote.py tap 0.5 0.5
python3 client/kuma_remote.py longpress 0.5 0.5 --duration 800
python3 client/kuma_remote.py swipe 0.5 0.8 0.5 0.3
python3 client/kuma_remote.py key back        # home, recents, notifications,
                                              # quicksettings, lock, wake, enter
python3 client/kuma_remote.py text "hello"    # into the focused field
python3 client/kuma_remote.py apps
python3 client/kuma_remote.py launch com.example.app
python3 client/kuma_remote.py files /storage/emulated/0/Download   # direct only
python3 client/kuma_remote.py get /storage/emulated/0/Download/file.pdf
```

Prefer launch with a package name over hunting for an icon on the home
screen. Prefer tapping a visible search field and typing over scrolling
through long lists. After typing, screenshot before pressing enter, so a
wrong autocomplete cannot send the wrong thing.

Screenshots are JPEG. On a slow link a full-size shot can take a while.
Lower the quality with shot --quality 55, or request
/api/shot.jpg?scale=0.5&quality=70 through RelaySession for a smaller
image that still reads well.

## Safety rules

- Payments, purchases, transfers, and spending in-game currency need the
  owner's explicit confirmation for that exact action, right before you
  tap. A general instruction to finish a task is not confirmation to pay.
- Do not log in to the owner's accounts, type their passwords, or read
  one-time codes aloud or into logs. If a task reaches a login wall, stop
  and hand it back to the owner.
- Deleting data, uninstalling apps, changing security settings, and
  sending messages as the owner all need explicit confirmation first.
  Show the owner what is about to happen, in plain words.
- If the screen does not match what you expected, stop and report what
  you see. Do not improvise through dialogs you do not understand,
  especially permission prompts. Read them, and ask when unsure.
- Screenshots can contain private information: messages, notifications,
  account names, balances. Keep them in the working session. Do not post
  them anywhere public, and do not keep copies after the task unless the
  owner asks.
- File access is off unless the owner turned it on in the app. If it is
  off, do not work around that. Ask.
- Leave the phone in a sane state when you finish. Close what you opened
  if the owner would want that, and say where you left it.

## Troubleshooting

- Accessibility will not enable: restricted settings are probably still
  blocked for the sideloaded app. The owner allows them from App info,
  then enables the service again.
- Status works but taps do nothing: the accessibility service is likely
  off or was killed by battery management. Ask the owner to check it in
  the app and allow background running.
- Stream stopped working after a restart: Android asks for screen capture
  consent again after every restart or force-stop. Screenshots and
  control keep working without it. The owner re-approves capture in the
  app if the stream is needed.
- Relay connects but approval never arrives: check the phone is connected
  to the same relay address and room code, and that the relay is bound to
  an address the tailnet can reach. A relay bound to 127.0.0.1 only
  answers its own machine.
- Screenshot requests time out: the image is probably large and the link
  slow. Drop the quality or scale, and give the request a longer timeout
  before assuming the phone is stuck.
- Pairing denied or fingerprint mismatch: stop. Do not retry in a loop.
  Report it to the owner and let them decide.

## Honest limits

Relay mode is a prototype. It is not WebRTC, sessions have no persistent
identity, so every session needs a new approval, and only one controller
can be paired at a time. The fingerprint check is manual. Direct mode is
the steadier daily path. An agent driving a phone will eventually tap the
wrong thing, which is why the screenshot after every action matters more
than speed.
