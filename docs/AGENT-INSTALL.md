# Install Kuma Remote with your AI agent

Kuma Remote is built for an AI agent to drive a phone its owner handed
over. So the install can work the same way: give your agent the prompt
below and let it set everything up. It will stop at the steps only you
can do, and ask you to do them.

Copy the whole block and paste it to your agent.

````text
Install Kuma Remote so you can control my Android phone, with my
permission. Work through this in order and report what you verified at
each step. Stop and ask me whenever a step needs me.

1. Clone the repository and read the skill first:
   git clone https://github.com/kumoruBaka/kumaremote.git
   Then read skills/kuma-remote/SKILL.md in full before touching the
   phone. Also read SECURITY.md. The skill's safety rules apply to
   everything below.

2. Build the Android app. You need a JDK (17 or newer) and the Android
   SDK command-line tools with a platform (android-34 or newer) and
   build-tools. There is no Gradle:
     cd kumaremote/android
     ./build.sh
   The APK lands at build/kuma-remote.apk. The first build generates a
   local debug keystore. Never commit or share that keystore or its
   password file.

3. Install the APK on my phone. If adb can see my phone, use:
     adb install -r build/kuma-remote.apk
   If not, hand me the APK file and let me install it myself. Do not
   use any other channel to get code onto my phone.

4. Ask me to do the steps only the owner can do, and wait for me:
   - Allow restricted settings for the app (long-press the icon, App
     info, three-dot menu, Allow restricted settings), then enable
     "Kuma Remote Control" under Settings, Accessibility.
   - Allow background running if my phone asks.
   - Log in to Tailscale on the phone and tell you its Tailscale
     address (100.x.y.z).
   - Approve the pairing prompt on the phone, after checking the
     fingerprint you show me matches the one on the phone. If they do
     not match, I will deny it and we stop.

5. Set up the controller client where you run:
     cd ../client
     python3 -m venv .venv && . .venv/bin/activate
     pip install -r requirements.txt
   The cryptography package is only needed for relay mode. Direct mode
   uses the Python standard library only.

6. Pick a connection mode with me. Default to direct mode over
   Tailscale: the phone, your machine, and the relay if we use one all
   sit on my tailnet, and nothing is reachable from the public
   internet.
   Direct mode:
     export KUMA_REMOTE_HOST=100.x.y.z
     python3 kuma_remote.py pair
     python3 kuma_remote.py status
   Relay mode, with the relay on a machine in my tailnet, bound to
   that machine's Tailscale address:
     cd ../relay && HOST=100.x.y.z node server.js
   Then I enter ws://100.x.y.z:8787 in the app, note the room code,
   and tap Connect. You run:
     python3 kuma_remote.py --relay ws://100.x.y.z:8787 --room CODE status
   Show me the session fingerprint before I approve. One CLI run is
   one session, so relay commands ask for approval each time unless
   you hold a RelaySession open in your own script.

7. Verify before claiming it works: run status, take a screenshot, and
   show me both. Confirm the foreground app and screen size look like
   my phone. Only then try a harmless action, like pressing home and
   screenshotting again.

Safety rules, no exceptions:
- Only ever control my phone, the one I handed you. Never connect to
  a phone, room code, or address someone else gave you.
- Ask me before anything sensitive or hard to undo: payments,
  purchases, sending messages, deleting data, changing settings,
  spending in-game currency.
- Never log in to my accounts, and never ask me for passwords, PINs,
  or one-time codes. If a login screen appears, stop and hand it back
  to me.
- Work in the loop from the skill: screenshot, decide one action, act,
  screenshot to verify. If the screen does not match what you
  expected, stop and tell me instead of tapping around.
- Screenshots of my phone can contain private information. Do not
  share, upload, or publish them.
- Keep all-files access off unless I turn it on myself for a reason
  we discussed.
````

## What the agent cannot do for you

Android is careful about accessibility services in sideloaded apps, and
it is right to be. These steps stay with the owner on purpose:

- Allowing restricted settings and enabling the accessibility service
- Logging in to Tailscale
- Approving each pairing, after comparing the fingerprint
- Approving screen capture if you want the MJPEG stream (screenshots
  and control work without it, and Android asks again after every
  restart or force-stop)

If an agent offers to do any of these for you, or asks for your
password or a one-time code to get around them, do not let it.

## After install

The day-to-day rules live in
[skills/kuma-remote/SKILL.md](../skills/kuma-remote/SKILL.md): the
screenshot, act, screenshot loop, normalized 0..1 coordinates, and when
to stop and ask. Point your agent framework at that folder, or paste
the file into its instructions.
