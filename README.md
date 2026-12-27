# DisplaySwarm

Use your Android phones or tablets as a second monitor/speaker for your Linux PC, over USB or Wi-Fi. Several devices can be connected at once.

[![Download AppImage](https://img.shields.io/badge/Download-AppImage-2ea44f?style=for-the-badge&logo=linux&logoColor=white)](https://github.com/ratan00/displayswarm/releases/latest)
[![Download APK](https://img.shields.io/badge/Download-Android%20APK-3ddc84?style=for-the-badge&logo=android&logoColor=white)](https://github.com/ratan00/displayswarm/releases/latest)

*Click a badge to open the latest release, then pick the `.AppImage` or `.apk` file under Assets.*

## Features

- Low-latency H.264 video (hardware encoding via VAAPI)
- USB (Android Open Accessory, no ADB needed) or Wi-Fi with TLS and PIN pairing
- Touch, multi-touch gestures and pressure/tilt stylus input
- Extend, mirror, or use the phone as your main screen
- Laptop audio on the phone, phone microphone to the laptop, synced across devices
- Phone-to-phone sound, without a PC: one phone plays, up to 8 others scan its code and hear it, encrypted, over the same Wi-Fi or hotspot
  - Built-in player, with no permission prompt or account: songs from [Audius](https://audius.co), radio stations from [Radio Browser](https://www.radio-browser.info), or audio files on the phone. A search goes from the phone straight to that service
  - Favourites, playlists, a queue, shuffle and repeat, and controls on the lock screen. It also plays with no other phone around
  - Or the sound of other apps (Android 10+, behind Android's screen-recording prompt). Calls are never shared, and apps can refuse to have their sound captured
  - The phones keep in sync: each measures its delay all the time and all play at the pace of the slowest. **Sync now** measures again, a switch turns it off, and a slider makes up for a slow Bluetooth speaker. With other apps' sound, only the listening phones can be kept in sync with each other
  - New, not yet tried on real phones
- Clipboard sharing and file transfer
- Phone battery on the host, per-device settings
- Optional automatic screen scaling for the phone's monitor (KDE, GNOME); switch it off in the host or in the Android app settings

## Works fine on

- KDE Plasma 6 (Wayland)
- GNOME (Wayland). Don't use the display-switch key (F4) while streaming; it can crash gnome-shell (a mutter bug). Change roles in the app instead.
- X11 desktops (Cinnamon, XFCE, MATE, ...)(not 100%)

## Limited support

- COSMIC: partial(mirror only)
- Windows 10/11 host: new, lightly tested (see [Windows](#windows))
- Sway: Extend creates a virtual output sized to the phone and removes it afterwards, with no screen-share dialog. Tested against a headless Sway 1.9 only, not with a phone. Phone as main screen is not available (Sway has no primary monitor)
- Hyprland: the same through `hyprctl`, but never run on a real Hyprland yet
- Other wlroots compositors: not supported yet

Tested so far on one machine, so other GPUs and drivers may need fixes.

## Install

From the next release on, downloads come with `SHA256SUMS`; check one with `sha256sum -c --ignore-missing SHA256SUMS`.

Download the latest packages and the Android app from the **[Releases page](https://github.com/ratan00/displayswarm/releases)**:

| Platform | File |
|---|---|
| Arch / CachyOS / Manjaro | `displayswarm-*.pkg.tar.zst` (`sudo pacman -U file`) |
| Debian / Ubuntu | `displayswarm_*_amd64.deb` (`sudo apt install ./file`) |
| Any Linux | `DisplaySwarm-*.AppImage` (`chmod +x` and run) |
| Windows 10/11 (64-bit) | `DisplaySwarm-*-windows-x64.zip` (unzip and run `displayswarm.exe`) |
| Android 8+ | `DisplaySwarm-*.apk` |

The Android app checks the Releases page when you open its Settings and tells you when a newer version is out. It opens the download page; it never installs anything by itself.

Then start DisplaySwarm on the PC, open the app on the phone and connect by USB cable or pick the PC in the list over Wi-Fi. On Wi-Fi a firewall may block the phone; the host has an "Open firewall port" button for ufw/firewalld.

### USB permission (udev rule)

The `.pkg.tar.zst` and `.deb` packages install a udev rule that lets your logged-in user open a phone in Android accessory mode (`18d1:2d00`-`2d05`). Without it, USB only works while USB debugging is on, because systemd grants access only to the accessory modes that include an adb interface. With debugging off the host gets "permission denied" and never reaches the app.

The AppImage cannot install it, so create the rule once and replug the phone (this needs no copy of the repo):

```bash
echo 'SUBSYSTEM=="usb", ATTR{idVendor}=="18d1", ATTR{idProduct}=="2d0[0-5]", TAG+="uaccess"' \
  | sudo tee /etc/udev/rules.d/70-displayswarm-aoa.rules
sudo udevadm control --reload
```

The rule only grants access to the logged-in user while the phone is plugged in, and does not affect the phone's normal (MTP) mode. If USB still does not connect, the host log (`journalctl --user -u displayswarm-hostd`) says "permission denied opening the phone".

## Pairing over Wi-Fi

A phone pairs once per PC. Either way needs you at both screens:

- **Code:** on the PC click **Show pairing code** on the Devices page, then tap **Scan pairing code** in the app. The code carries the PC's certificate fingerprint and a one-time secret, works for one phone and runs out after 3 minutes. On a PC without a desktop, `displayswarm-hostd --pair-qr` prints it in the terminal.
- **PIN:** pick the PC in the app's list and type the PIN the PC shows. The PIN is checked with SPAKE2, so it cannot be recovered from the network traffic.

The connection is TLS, and the phone refuses a PC whose certificate changed. USB sessions do not pair: they need the cable and Android's accessory prompt. "Skip pairing" lets any device on the network see the screen and control the PC; leave it off unless you trust everyone on it.

## Windows

Unzip `DisplaySwarm-*-windows-x64.zip` anywhere, keep the DLLs next to the `.exe` files and run `displayswarm.exe`; it starts the background host itself. Needs 64-bit Windows 10 (1903+) or 11. Nothing else to install; the zip carries FFmpeg's DLLs.

- **Encoder:** the first one that opens wins: NVENC, then Intel Quick Sync, AMD AMF, Media Foundation, and software libx264 as the last resort. A current GPU driver gives the lowest latency.
- **Firewall:** on Wi-Fi, Windows asks to allow `displayswarm-hostd.exe` the first time it listens. Allow it on private networks. USB needs no rule.
- **USB with USB debugging off:** most phones need [UsbDk](https://github.com/daynix/UsbDk/releases) on the PC for this. The app says so when it is missing. With USB debugging on, or over Wi-Fi, it is normally not needed.
- **Extend mode (optional):** the phone as an extra monitor needs DisplaySwarm's display driver. The app offers to install it (one administrator prompt, no Windows test mode); `displayswarm-hostd --uninstall-display-driver` removes it. Mirror works without it.
- **Licence:** the zip bundles the GPL build of FFmpeg, so its licence text is included.

Build from source (PowerShell; needs MSVC build tools, LLVM for bindgen, and the BtbN `win64-gpl-shared` FFmpeg build n8.1 unpacked somewhere):

```powershell
$env:FFMPEG_DIR = 'C:\deps\ffmpeg'                   # contains bin\, lib\, include\
$env:LIBCLANG_PATH = 'C:\Program Files\LLVM\bin'
$env:PATH = "$env:FFMPEG_DIR\bin;$env:PATH"          # so the exes find the DLLs when run from cargo
cd host; cargo build --release                       # target\release\displayswarm.exe, displayswarm-hostd.exe
cd ..; packaging\windows\package.ps1                 # the zip
```

## Screenshots

The host window on the PC: connected devices on the left, the selected device's role, live stats and settings on the right. It uses the same dark look as the Android app.

![DisplaySwarm host window](docs/screenshots/host.png)

The Android app, choosing what the device does (mirror, extend, mirror one window, drawing tablet, input pad):

![DisplaySwarm Android app, change role dialog](docs/screenshots/phone.jpg)

## Build from source

```bash
# Host (Rust, Slint UI). Needs ffmpeg, x264, pipewire, opus dev libraries and clang.
cd host && cargo build --release          # binaries: displayswarm, displayswarm-hostd

# Android app (JDK 17, Android SDK)
cd client-android && ./gradlew assembleDebug

# Packages
cd packaging/arch && makepkg -f           # Arch package
packaging/debian/build-deb.sh             # .deb
packaging/appimage/build-appimage.sh      # AppImage
```

Tests: `cargo test` in `host/` and `lamco-pipewire/`, `./gradlew testDebugUnitTest` in `client-android/`. Every push runs them, and a type-check of the Windows host. Tagging `vX.Y.Z` builds and publishes every package through GitHub Actions.

## Help spread the word

If DisplaySwarm is useful to you, please star the repo and tell others. More fixes and desktop support are coming. Bug reports and pull requests are welcome.

## License

GPL-3.0. Third-party notices are in [NOTICE](NOTICE).

Security problems: see [SECURITY.md](SECURITY.md). Building and testing: [CONTRIBUTING.md](CONTRIBUTING.md).
