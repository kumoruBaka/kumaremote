# Emulator test notes (instabox Android box)

Verified on 2026-12-20 against a live instabox `android` template box named
`kuma-remote-test`. Everything below marked "verified" was run for real;
anything else is the planned procedure for the APK end-to-end test.

## The box

- Template: `android` (version `2026-12-17.tf3b7455d`), 4 vCPU, 8 GiB RAM,
  24 GiB root disk, 20 GiB `/data`. Free plan: 1 box, max 120 minutes per
  run, auto-suspend after 30 minutes idle.
- Create (only if `instabox ls` shows no box; the free plan allows one):

  ```sh
  instabox ls --json
  instabox create --name kuma-remote-test --template android
  ```

- Access from the machine where the CLI is signed in:

  ```sh
  instabox exec kuma-remote-test -- '<command>'   # one command, no SSH client
  instabox ssh kuma-remote-test -- '<command>'    # or an interactive shell
  instabox push kuma-remote-test ./app.apk /tmp/app.apk
  instabox pull kuma-remote-test /tmp/out.mp4 ./out.mp4
  instabox port-forward kuma-remote-test 18787:8787   # laptop 127.0.0.1:18787 to box 8787
  ```

- Session handling: `instabox suspend kuma-remote-test` pauses with processes
  kept, `instabox resume kuma-remote-test` picks up where it left off,
  `instabox wake kuma-remote-test` resumes a box that paused itself.
  `instabox stop` shuts it down (disks stay). Do not `rm` the box between
  test rounds; recreating burns a fresh 120 minute run and a new emulator.

## Emulator facts (verified)

The "emulator" is redroid in a Docker container on the box, not the classic
Android Emulator. That changes the networking (see below).

```text
$ adb devices -l
emulator-5554  device product:redroid_x86_64 model:redroid14_x86_64 device:redroid_x86_64
$ adb shell getprop ro.build.version.release   # 14
$ adb shell getprop ro.build.version.sdk       # 34
$ adb shell getprop ro.product.cpu.abi         # x86_64
$ adb shell wm size                            # Physical size: 720x1280
$ adb shell wm density                         # Physical density: 320
$ adb shell getprop sys.boot_completed         # 1
```

Android `/data` had about 14 GiB free; the box root disk about 15 GiB free
and `/data` about 16 GiB free at check time. The APK must ship an x86_64
build (or be pure Kotlin/Java with no native libs) to install here.

## Tools inside the box (verified)

| Tool | State |
| --- | --- |
| adb | 1.0.41, `/usr/local/bin/adb`, device `emulator-5554` already attached |
| node / npm | v22.23.5 / 10.9.9 |
| python3 / pip3 / uv | 3.13.5 / pip 25.1.1 / uv present |
| python `cryptography`, `websockets` | NOT installed; use a venv (`uv venv` or `pip install --user`) if the controller needs them |
| curl | 8.14.1 on the box host; the Android image has no curl or wget, only toybox `nc` and `ping` |
| ffmpeg | NOT installed in the box; probe and convert pulled videos on the dev machine |
| scrcpy | present (`/usr/local/bin/scrcpy`) if a live view is needed |

So the relay server and the Python controller can both run inside the box
(Node relay as-is; Python controller after installing its deps into a venv).
Nothing needs a public deploy for the test.

## Networking between app, relay, and controller (verified)

Android sits on the Docker bridge: Android is `172.17.0.2/16`, the box host
is `172.17.0.1` on `docker0`. Re-derive both after any box recreate:

```sh
ip -br addr show docker0        # host side, e.g. 172.17.0.1/16
adb shell ip -br addr           # Android side, e.g. eth0 172.17.0.2/16
```

Tested with a throwaway HTTP/TCP server on the box host, port 8787:

1. App side to host, `172.17.0.1:8787`: WORKS both ways. From Android,
   `printf 'GET /ping.txt HTTP/1.0\r\n\r\n' | nc -w 5 172.17.0.1 8787`
   returned the file, and a TCP echo server on the host received the
   payload from `172.17.0.2` and replied. This is the path to use:
   run relay and controller on the box host bound to `0.0.0.0:8787`
   (or the chosen port), and point the app at `ws://172.17.0.1:8787`.
   The same address serves direct mode (controller listening on the host,
   app connecting to it) and relay mode (both app and controller connect
   to the relay on the host). No port publishing, no public URL.
2. Classic emulator host alias `10.0.2.2:8787`: FAILS (`nc: connect:
   Connection refused`). Redroid has no such alias. Do not use it in
   pairing instructions for this box.
3. `adb reverse tcp:8787 tcp:8787` then Android to `127.0.0.1:8787`:
   UNRELIABLE here. The connection reached the host server, but the
   payload arrived empty and no reply came back in the test. Do not rely
   on adb reverse for pairing on this box; use the Docker host address.
4. Laptop to box service: `instabox port-forward kuma-remote-test
   18787:8787` WORKS (verified with curl from the laptop to
   `127.0.0.1:18787`). Use this if the controller must run on the laptop
   while the relay runs in the box, or to inspect a box service locally.
   It listens on laptop loopback only and publishes nothing.

Cleartext note: `ws://172.17.0.1:...` is cleartext to a private IP. If the
app blocks cleartext traffic, the test build needs a network security
config exception for the test, or use `wss://` with a locally trusted
certificate. Check this first if the app connects from a real phone but
not from this emulator.

## Installing the APK and enabling accessibility

Run inside the box (push the APK in first with `instabox push`), or use
`tools/run-emulator-test.sh`, which does these steps:

```sh
adb wait-for-device
adb shell getprop sys.boot_completed          # expect 1 before installing
adb install -r /tmp/app.apk
adb shell settings put secure enabled_accessibility_services \
  id.kumadigital.kumaremote/id.kumadigital.kumaremote.ControlAccessibilityService
adb shell settings put secure accessibility_enabled 1
adb shell settings get secure enabled_accessibility_services   # verify
adb shell monkey -p id.kumadigital.kumaremote -c android.intent.category.LAUNCHER 1
```

Notes:

- Enabling the service through `settings put` over adb skips the
  "restricted settings" block that Android 13+ shows for sideloaded apps
  in the Settings UI. That block only guards the UI toggle; the secure
  setting itself is the same one the UI writes.
- `enabled_accessibility_services` is a colon separated list. If another
  service is already enabled, append with a colon instead of overwriting.
  The helper script does this.
- After reinstalling (`adb install -r`), re-check the setting; a reinstall
  can drop the enabled service on some builds. Re-run the two
  `settings put` commands if the service is gone.
- Do not sign in to any account in the emulator. The test needs none.

## Pairing during the test

Direct mode (controller on the box host):

1. Start the controller on the box host listening on `0.0.0.0:8787`
   (install Python deps in a venv first if needed).
2. In the app, pair with host `172.17.0.1`, port `8787`, plus whatever
   code or key the pairing flow shows.
3. Sanity check from Android before blaming the app:
   `adb shell 'echo hi | nc -w 5 172.17.0.1 8787'` should reach the
   controller and get a reply or at least a logged connection.

Relay mode (relay on the box host):

1. Start the relay on the box host, bound to `0.0.0.0:8787`.
2. Point both the app and the controller at `ws://172.17.0.1:8787`
   (controller is on the same host, so `ws://127.0.0.1:8787` also works
   for it; the app must use `172.17.0.1`, not loopback).
3. If the controller runs on the laptop instead, forward the relay port
   first: `instabox port-forward kuma-remote-test 18787:8787`, then the
   controller connects to `ws://127.0.0.1:18787`.

## Screen recording and screenshots (verified)

```sh
adb shell input keyevent KEYCODE_WAKEUP
adb shell screenrecord --time-limit 30 /sdcard/demo.mp4
adb pull /sdcard/demo.mp4 /tmp/demo.mp4        # then instabox pull to the laptop
adb exec-out screencap -p > /tmp/shot.png      # single screenshot, verified 720x1280 PNG
```

Verified result: an 8 second recording with swipes produced a 1.6 MB
H.264 MP4, 720x1280, 51 frames. Two quirks to expect:

- `screenrecord` only encodes frames when the screen changes. A static
  screen records a single frame, and ffprobe reports duration `N/A`.
  Keep the UI moving during a demo take, and do not trust the container
  duration; check frame count with
  `ffprobe -count_frames -select_streams v:0 -show_entries stream=nb_read_frames`.
- The file duration can be shorter than `--time-limit` because trailing
  static seconds add no frames. Pad or trim on the dev machine with
  ffmpeg (the box has none) if the demo needs an exact length.

For a scripted demo, start `screenrecord` in the background, drive the UI
with `adb shell input tap/swipe/keyevent` (or through the controller
itself, which is the point of the test), then wait for the recorder.

## Cleanup after a test round

- Stop throwaway servers and remove `adb reverse` rules
  (`adb reverse --remove-all`) so the next round starts clean.
- Pull videos and screenshots out before the session ends.
- Leave the box running if another round follows soon, or
  `instabox suspend kuma-remote-test` to save the run clock;
  `instabox resume kuma-remote-test` brings it back with processes kept.
  Remember the 120 minute per run cap and the 30 minute idle
  auto-suspend; a runtime pause can also impose a cooldown before the
  next wake on the free plan.
