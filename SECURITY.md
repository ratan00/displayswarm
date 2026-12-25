# Security policy

## Reporting a vulnerability

Please report it privately, through GitHub's private vulnerability reporting:
[Security > Report a vulnerability](https://github.com/ratan00/displayswarm/security/advisories/new).
Do not open a public issue for it. Fixes go into the next release; only the latest release is
supported.

## What a connected phone can do

A phone that is let in can see the PC's screen and control its mouse, keyboard, touch and pen,
and can use the features built on the session (audio, clipboard, file transfer). Treat pairing a
phone like handing someone the PC.

## How a phone is let in

**Wi-Fi.** The host listens on the network (TCP 9999 by default) with TLS, using a self-signed
certificate it generates once. There is no certificate authority: the phone pins the certificate's
SHA-256 fingerprint and refuses a different one afterwards. A new phone pairs in one of two ways:

- **One-time code** (QR): carries the fingerprint and a 128-bit secret, works for one phone and
  expires after 3 minutes.
- **PIN**: 6 digits, valid for 2 minutes, checked with SPAKE2 (RFC 9382) bound to the certificate,
  so captured traffic cannot be used to test guesses and a man in the middle cannot complete it.
  An address is locked out for 30 seconds after 3 wrong PINs, and an offer is void after 10.
  Each further wrong PIN makes phones wait longer (up to an hour) before the PC shows a new one;
  a PIN or code opened on the PC itself is not held up.

After pairing the phone holds a random 32-byte token (sealed by the Android Keystore); the PC
stores only its SHA-256.

**USB** (Android Open Accessory) uses no TLS and no pairing. It is trusted through physical
access: someone has to plug the phone in and accept Android's accessory prompt on it. Anyone who
can do that with their own phone gets the access described above.

## Settings that remove protection

- **Skip pairing** (or `DISPLAYSWARM_ALLOW_UNPAIRED=1`): any device that can reach the port is let
  in, without a PIN or token. The connection is still TLS, but a phone connecting for the first
  time cannot verify which PC it reached. Use it only on a network where you trust everyone.
- `DISPLAYSWARM_INSECURE_TCP=1`: for development only. No TLS and no pairing. It listens on
  loopback unless `DISPLAYSWARM_BIND` widens that; never widen it on a shared network.

## Phone-to-phone sound

The sound one phone shares with others is encrypted with AES-256-GCM under a key made for that
share and carried only in the scanned code. Every listener has the same key: anyone who sees or
photographs the code, and is on the same network, can listen.

## Logs

Pairing PINs are written to the host's log, so that a PC without a screen can be paired. The
copied debug report redacts them, but the raw log and the system journal do not: remove them
before you post log excerpts.
