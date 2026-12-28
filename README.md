# DisplaySwarm

![DisplaySwarm: turn your Android phones and tablets into extra monitors and speakers for your PC](docs/banner.png)

**Turn every phone and tablet you own into a screen, speaker, drawing tablet or touchpad for your PC.**
One app, several devices at once, over USB or Wi-Fi. Free and open source, with no account, ads or tracking.

[![Download for PC](https://img.shields.io/badge/Download-PC-2ea44f?style=for-the-badge)](https://github.com/ratan00/displayswarm/releases/latest)
[![Download APK](https://img.shields.io/badge/Download-Android%20APK-3ddc84?style=for-the-badge&logo=android&logoColor=white)](https://github.com/ratan00/displayswarm/releases/latest)

![The PC app: devices, roles and live stats](docs/screenshots/host.png)

<p align="center">
  <img src="docs/screenshots/phone-home.png" width="32%" alt="Phone app: your PCs">
  <img src="docs/screenshots/phone-roles.png" width="32%" alt="Phone app: choosing a role">
  <img src="docs/screenshots/phone-music.png" width="32%" alt="Phone app: music player">
</p>
<p align="center"><sub>The current apps, shown with sample devices and songs.</sub></p>

## Why DisplaySwarm

- **More screen, instantly.** Extend or mirror your desktop, mirror one window, or make the phone your main screen.
- **Fast.** GPU-encoded video: up to 60 fps at about 30 ms to the phone's screen, measured on a Windows laptop with Intel Quick Sync.
- **Real input.** Multi-touch, gestures, and a stylus with pressure and tilt.
- **Sound both ways.** PC audio on your devices, kept in sync, and on Linux the phone's microphone on the PC.
- **Private by design.** Encrypted Wi-Fi, paired by QR code or PIN. The PC link never goes through a cloud.
- **Everything else.** Shared clipboard, file transfer and per-device settings.
- **Music without a PC.** Play songs, radio or your own files on one phone and up to 8 others join by scanning a code.

The redesigned apps, code pairing, phone-to-phone music and the Windows app are newer than release 0.3.1. Until the next release, [build from source](CONTRIBUTING.md) to get them.

## Get started

1. Install the PC app and the Android app (Android 8+) from [Releases](https://github.com/ratan00/displayswarm/releases):

   | PC | File |
   |---|---|
   | Arch, CachyOS, Manjaro | `.pkg.tar.zst`: `sudo pacman -U file` |
   | Debian, Ubuntu | `.deb`: `sudo apt install ./file` |
   | Any Linux | `.AppImage`: `chmod +x` and run ([USB needs one more step](#usb-with-the-appimage)) |
   | Windows 10/11 | `.zip`, from the next release on: unzip and run `displayswarm.exe` |

2. Open both apps. Plug in the USB cable, or click **Show pairing code** on the PC and scan it with the phone. Release 0.3.1 pairs with a PIN.
3. Choose what the device does.

**On Windows:**

- **Extend** uses DisplaySwarm's own display driver. The app offers to install it (one administrator prompt); `displayswarm-hostd --uninstall-display-driver` removes it.
- **USB** with USB debugging off needs [UsbDk](https://github.com/daynix/UsbDk/releases) for most phones. The app says so when it is missing.

## What works where

| Desktop | State |
|---|---|
| KDE Plasma 6, GNOME (Wayland) | Works. On GNOME, avoid the display-switch key while streaming: it can crash gnome-shell |
| X11 (Cinnamon, XFCE, MATE) | Mostly works |
| Windows 10/11 | New. Extend works with two devices at once on a laptop with Intel graphics |
| Sway, Hyprland | Experimental, not yet tried with a phone |
| COSMIC | Mirror only |

## Where we're going

Goals, not features yet:

- **Every desktop, every GPU:** full Extend on Hyprland, Sway and COSMIC.
- **Sharper picture, less data:** HEVC, then AV1.
- **A whole room in sync:** phones playing as one speaker, with no echo.
- **The best second screen is the one already in your drawer.**

## USB with the AppImage

The other Linux packages set this up for you. Run it once, then replug the phone:

```bash
echo 'SUBSYSTEM=="usb", ATTR{idVendor}=="18d1", ATTR{idProduct}=="2d0[0-5]", TAG+="uaccess"' \
  | sudo tee /etc/udev/rules.d/70-displayswarm-aoa.rules
sudo udevadm control --reload
```

## More

[Build and contribute](CONTRIBUTING.md) · [Security](SECURITY.md) · [Development plan](docs/IMPROVEMENT_PLAN.md) · GPL-3.0, see [NOTICE](NOTICE)

If DisplaySwarm saves you from buying a monitor, give it a star.
