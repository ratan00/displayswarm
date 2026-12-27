# Contributing

Report security problems as described in [SECURITY.md](SECURITY.md), not in public issues.

## Layout

| Path | Holds |
|---|---|
| `host/` | The PC host (Rust): `displayswarm` (window) and `displayswarm-hostd` (daemon) |
| `lamco-pipewire/` | PipeWire capture library the Linux host uses |
| `client-android/` | The Android app (Kotlin, with a small C library for Opus) |
| `protocol/` | Wire-format test vectors shared by host and app |
| `driver/idd/` | The Windows display driver behind Extend |
| `packaging/` | .deb, Arch, AppImage and Windows packaging, systemd unit, udev rule |

`docs/IMPROVEMENT_PLAN.md` says what is being worked on.

## Host

CI builds with Rust 1.98.1 on Ubuntu 24.04. Packages needed there:

```sh
sudo apt-get install build-essential pkg-config clang libclang-dev \
  libavcodec-dev libavformat-dev libavutil-dev libavfilter-dev libswscale-dev libx264-dev \
  libpipewire-0.3-dev libopus-dev libxcb1-dev libx11-dev libfontconfig-dev \
  libgbm-dev libxkbcommon-dev libwayland-dev libudev-dev libssl-dev libegl-dev
```

Run these in `host/`; CI runs the first two. Keep the build free of compiler warnings.

```sh
cargo test --locked
cargo clippy --locked --all-targets -- -A clippy::all -D clippy::correctness \
  -D clippy::suspicious -A clippy::missing_transmute_annotations
cargo build --release --locked
```

Also `cargo test --locked` in `lamco-pipewire/`. To type-check the Windows code from Linux
(needs `gcc-mingw-w64-x86-64`, `g++-mingw-w64-x86-64` and the Rust target):

```sh
cargo check --locked --lib --bins --no-default-features --target x86_64-pc-windows-gnu
```

### On Windows

PowerShell; needs the MSVC build tools, LLVM, and the BtbN `win64-gpl-shared` FFmpeg build n8.1 unpacked somewhere:

```powershell
$env:FFMPEG_DIR = 'C:\deps\ffmpeg'                   # contains bin\, lib\, include\
$env:LIBCLANG_PATH = 'C:\Program Files\LLVM\bin'
$env:PATH = "$env:FFMPEG_DIR\bin;$env:PATH"          # so the exes find the DLLs
$env:CMAKE_POLICY_VERSION_MINIMUM = '3.5'            # only CMake 4 and newer need it
cd host; cargo build --release
cd ..; packaging\windows\package.ps1                 # the zip
```

The zip includes the display driver in `driver/idd`. Building that needs the Windows SDK and the
unpacked `Microsoft.Windows.WDK.x64` NuGet package, with `$env:WDK_DIR` pointing at it; without them,
pass `-NoDriver` to `package.ps1`.

### Linux packages

```sh
cd packaging/arch && makepkg -f           # Arch
packaging/debian/build-deb.sh             # .deb
packaging/appimage/build-appimage.sh      # AppImage
```

### Ignored tests

Tests that need a desktop session, real hardware or a kernel module are `#[ignore]`d, so CI does
not run them. Some change your monitor layout or open portal dialogs: read a test's comment first,
then run it by name.

```sh
cargo test --lib <name> -- --ignored --nocapture
```

Other tests must not change the developer's desktop, network or real configuration.

## Android app

Needs JDK 17, Android SDK 36, NDK 27.0.12077973 and CMake 3.22.1. In `client-android/`:

```sh
./gradlew testDebugUnitTest assembleDebug
```

## Protocol changes

Every wire-format change gets vectors in `protocol/v2-vectors.txt`, and both sides check them:
`host/src/protocol/wire/tests.rs` and the app's `WireTest.kt`. Regenerate from the Rust side with

```sh
cargo test --lib print_golden_vectors -- --ignored --nocapture
```

## Dependencies

The `advisories` workflow runs `cargo audit` weekly and when a manifest or lock file changes.
GitHub Actions are pinned to commit SHAs with the version in a comment; keep it that way.

## Pull requests

A change is done when its tests pass and it was run, or the description says what was not tried.
Do not advertise a feature before it works end to end.
