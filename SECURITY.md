# Security

Kuma Remote gives a paired controller real control over a phone: taps,
swipes, typed text, app launches, screenshots, and optionally file access.
Treat pairing like handing someone your unlocked phone.

## How access is gated

Direct mode:

- The phone only accepts connections from Tailscale addresses
  (100.64.0.0/10) or loopback. LAN and public connections are refused even
  with a valid token.
- Every new controller must be approved on the phone. Approval issues a
  token. Revoking in the app invalidates all tokens at once.
- Traffic is plain HTTP inside the Tailscale tunnel. Tailscale encrypts it
  in transit. Do not port-forward the phone server to the internet.

Relay mode:

- The phone dials out to a relay you run. Nothing listens on the phone for
  relay traffic.
- Commands and screenshots are encrypted end to end between controller and
  phone (ephemeral P-256 ECDH, HKDF-SHA256, AES-256-GCM). The relay routes
  frames it cannot read. See docs/PROTOCOL.md for the full scheme.
- Every relay session needs approval on the phone. Keys are per session, so
  approval does not carry over.
- Compare the session fingerprint on the phone and the controller before
  approving. That check is what stops a hostile relay from swapping keys.
- The room code is a bearer secret for joining a room. Anyone who has it can
  ask to pair. The approval tap on the phone is the real gate, so read the
  prompt before approving.
- Run the relay inside your tailnet when you can, bound to the host's
  Tailscale address. Plain ws:// is fine on that path. The tailnet
  connection is encrypted, and the payloads carry their own end-to-end
  encryption. The room code, approval, and fingerprint check still apply.
- Use wss:// (TLS) when the relay is reachable from the internet. Plain
  ws:// still keeps payloads encrypted, but room codes, public keys, timing,
  and frame sizes are visible on the path.

## Permissions on the phone

- Accessibility service: required for taps, swipes, and text input. This is
  the permission that makes remote control possible at all.
- Screen capture consent: required for the MJPEG stream in direct mode.
  Android asks again after every restart or force-stop. Screenshots through
  the accessibility service work without it.
- All-files access: optional, off unless you turn it on in the app. It
  enables listing and downloading files from shared storage. Leave it off if
  you do not need it.
- Battery exemption: optional, keeps the server alive on aggressive OEM
  battery managers.

## Known limits

- No persistent device identity in relay mode yet. A new session means new
  keys and a new approval.
- Fingerprint comparison is manual. Skip it and you trust the relay not to
  man in the middle the key exchange.
- An AI controller can tap the wrong thing. Keep a human in the loop for
  payments, deletions, and anything irreversible.
- Sideloaded builds hit Android restricted-settings rules when enabling
  accessibility. That is Android working as intended. Only install builds
  you compiled yourself or got from a source you trust.

## Reporting a problem

Open a GitHub issue for ordinary bugs. For something that lets an unpaired
controller reach a phone, contact the maintainer privately first and give a
fix a chance to land before posting details.
