# Roadmap

Where relay mode goes next, in the order it probably makes sense.

Tailscale is the transport this project is built around. Direct mode runs
over the tailnet, and the recommended relay setup puts the relay on a
machine in the same tailnet, bound to its Tailscale address. That keeps
the whole path private without anyone hosting a public relay. The items
below build on that. None of them replaces it.

## Direct peer-to-peer transport

Relay mode today forwards encrypted frames through a server you run. The
next step is a direct connection between controller and phone, with the
relay reduced to signaling: introducing the two peers, then getting out of
the way.

WebRTC DataChannel is the obvious candidate. It brings ICE for NAT
traversal, DTLS encryption, and a mature stack on Android. The cost is a
large native library in an app that currently builds with no dependencies,
plus a WebRTC stack on the controller side. That trade is worth making once
the relay prototype has real users asking for lower latency.

A TURN server stays in the design as the fallback for networks where direct
connections fail. coturn is the usual choice. TURN traffic would carry the
same end-to-end encrypted payloads, so the TURN operator sees metadata, not
commands or screenshots.

## Persistent device identity

Relay sessions currently use fresh keys and need an approval tap every time.
A persistent identity key on the phone, pinned by the controller after the
first approved pairing, would let known controllers reconnect without a
prompt while still blocking strangers. Revocation would live in the app,
next to the existing token list.

## QR pairing

Typing a room code and relay URL by hand is fine for testing and annoying
after that. A QR code on the phone screen carrying relay URL, room code,
and the phone fingerprint would make first pairing one scan, and the
fingerprint check automatic instead of manual.

## Streaming over relay

Direct mode has an MJPEG stream. Relay mode is request and response only.
Screenshots at a few frames per second cover most agent work, but a real
stream over the relay channel, or WebRTC video once that lands, would help
human operators.

## A hosted relay option, maybe

Running the relay on a machine in your tailnet covers the intended use.
For people who cannot keep a machine online, a relay variant that deploys
to a free hosting tier, Cloudflare Workers or something similar, could
lower the setup cost. It would still forward only encrypted frames, and
the approval and fingerprint checks would stay. This is a maybe, not the
main path. Public hosting brings its own limits, and the tailnet setup
avoids all of them.

## Releases

- Signed APK on GitHub Releases, built from a tagged commit.
- Python controller on PyPI once the CLI settles.
- Relay as a small container image for people who prefer that to running
  Node directly.
