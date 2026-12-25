# DisplaySwarm development plan

Rewritten 2026-12-25. It replaces the review of 2026-11-16 (commit `2f7ee12`, which has the full
reasoning and sources behind the finding numbers S1-S8, G1-G9 and F1-F10 used in older commits).

## Where the project stands

`main` is release 0.3.1. Three lines of work exist beyond it:

| Branch | Holds | State |
|---|---|---|
| `claude/inspiring-knuth-9u6kgx` | Everything under "Done" below | Builds; host, IPC and Android unit tests pass; not tried on a real phone |
| `ccr-30a8a4d9-d7w5l3` | The November improvements | Fully contained in the branch above |
| `windows-host` | 17 commits of Windows work, tried on a real Windows PC | Merged into the branch above on 2026-12-25 |

### Done since 0.3.1

- **Security:** PIN pairing over SPAKE2; per-address lock-out and limits on unauthenticated
  connections; phones of the same model no longer un-pair each other; pairing tokens sealed by the
  Android Keystore and kept out of backups; IPC socket and pipe ownership checks.
- **Pairing by code:** shown in the host window or by `displayswarm-hostd --pair-qr`, scanned in the app.
- **File transfer** both ways, and **clipboard** on X11, GNOME (through Xwayland) and Windows.
- **Windows, tried on a real PC before the merge:** PC audio (WASAPI loopback), GPU capture and encoding,
  self-healing Extend, the USB accessory driver, the zip package.
- **Windows, compiles but not run:** typing, tray, start on login, firewall, monitor layout, clipboard,
  file dialog. The merged whole has not run on Windows either.
- **Slow links:** the encoder waits for the sender instead of forcing keyframes.
- **CI:** tests on every push for the host, `lamco-pipewire` and Android, and a Windows type-check.

## Rules for new work

- A change is done when its tests pass and it was run, or the plan says what was not tried.
- Nothing is advertised (README, capability, feature bit) before it works end to end.
- Protocol changes get vectors in `protocol/v2-vectors.txt`, checked by both sides.
- Tests must not change a developer's desktop, network or real configuration.

## Now: three independent streams

Each stream owns its files, so they can proceed in parallel.

### A. Extend on Sway and Hyprland

Owns `host/src/display/`, the output selection in `host/src/capture/`, and the wlroots input mapping.

1. Recognise the two desktops (`XDG_CURRENT_DESKTOP`, `SWAYSOCK`, `HYPRLAND_INSTANCE_SIGNATURE`).
2. A backend each behind the existing traits: create a headless output, set its mode and scale, report
   its region, remove it when the session ends, and clean up one left by a crash.
   Hyprland: `hyprctl output create headless <name>`, `keyword monitor`, `output remove`.
   Sway: `swaymsg create_output`, `output <name> mode/scale/position`, `output <name> unplug`.
3. Capture exactly that output, and map touch and pen onto it.

*Done when* a headless Sway creates, configures, lists and removes the output in an ignored-by-default
live test; Hyprland is covered by parser and command tests until someone runs it.

### B. Android platform update

Owns `client-android/`.

1. Current AGP, Gradle, Kotlin 2 with the Compose compiler plugin, `compileSdk` 36.
2. `targetSdk` stays at 34. Raising it changes insets, back handling and the rotation lock on tablets, and
   needs devices to check; it waits until Google Play or a device requires it.
3. Adaptive launcher icon in place of the system drawable.
4. A cached update check (GitHub limits anonymous calls per address).
5. Advertise HEVC only for a hardware decoder that handles the panel's size and rate (prepares N1).

*Done when* debug and release builds, unit tests and lint pass.

### C. Release and maintenance hardening

Owns `.github/`, `packaging/`, `host/dist/`, `host/src/daemon/diagnostics.rs` and top-level docs.

1. `release.yml`: read-only token by default, actions pinned to commits, no `curl | sh`, SHA-256 sums
   attached to the release, tests required before it publishes.
2. Dependabot for cargo, gradle and actions; an advisory check for Rust dependencies.
3. Compiler warnings to zero, then `clippy` in CI for the lints that matter (correctness, suspicious).
4. The copied debug report names what a bug report needs: distribution, kernel, desktop and session
   type, portal version, GPU and driver, encoder chosen and why others were refused.
5. One source for the systemd unit; `SECURITY.md`; `CONTRIBUTING.md`.

*Done when* CI is green and a manual `release` run builds every package without publishing.

## Next

| # | Item | Needs |
|---|---|---|
| M1 | **Run the merged Windows host.** Audio comes from `windows-host`, because that code ran on hardware. The November alternative, with the phone's microphone through a virtual cable, was dropped as untested; it is in commit `7970c39` if wanted. | A Windows PC |
| M2 | **Try it on devices:** pairing code, file transfer, rotation, a weak Wi-Fi link, two phones at once. | A phone and a tablet |
| M3 | **Release 0.4.0** once A-C, M1 and M2 are in. | M1, M2 |
| N1 | **HEVC** for network sessions: `hevc_vaapi`/`nvenc`/`qsv`/`amf`, VPS/SPS/PPS handling, choice in `HelloAck`, fall back to H.264 when the encoder does not open. | A GPU with an HEVC encoder |
| N2 | **Split `server.rs`** (4,700 lines) into accept, manager, session and pipeline. A pure move, once the streams above are merged. | A-C | **Run the merged Windows host.** Audio comes from `windows-host`, because that code ran on hardware. The November alternative, with the phone's microphone through a virtual cable, was dropped as untested; it is in commit `7970c39` if wanted. | A Windows PC |

## Later

- IPv6: dual-stack listener and discovery records.
- Clipboard change events in place of polling every 500 ms.
- Local-network permission, once Android enforces it.
- AV1, with the same shape as HEVC.
- COSMIC extend, if its portal offers virtual outputs.

## Decisions for the maintainer

1. **Bluetooth input mode:** `BluetoothHidInput` is written and tested but nothing opens it, and it costs
   four permissions. Recommendation: remove it unless input without host software is a goal.
2. **Wi-Fi Direct:** detection only, on both sides. Recommendation: remove it; a phone hotspot or USB
   covers the case.

Decided: Google Play is not a goal for now, so `targetSdk` stays at 34 (2026-12-25).
