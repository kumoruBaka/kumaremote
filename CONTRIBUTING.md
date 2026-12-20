# Contributing

Small project, plain tools. The Android app builds with aapt2, javac, d8,
zipalign, and apksigner. There is no Gradle and no AndroidX. The relay is
Node with no dependencies. The controller is Python.

## Ground rules

- Keep dependencies at zero unless there is a strong reason. Every new
  dependency is something a self-hoster has to trust.
- Security changes need a plain explanation of what an attacker could do
  before and after.
- UI follows stock Android. If a screen would look out of place in AOSP
  Settings, it probably does not belong here.
- Test on an emulator or a spare phone, not on the phone you bank with.

## Layout

- android/ is the phone app.
- relay/ is the self-hosted relay server.
- client/ is the Python controller for both modes.
- docs/ holds the relay protocol and the roadmap.
- tools/ holds emulator test notes and scripts.

## Sending a change

Fork, branch, and open a pull request with a short description of what
changed and how you tested it. Screenshots help for UI changes, light and
dark both.
