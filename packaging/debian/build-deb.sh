#!/bin/sh
# Builds displayswarm_<version>_amd64.deb from host/target/release (run `cargo build --release`
# in host/ first, on the Debian/Ubuntu release you are targeting: the ffmpeg soname is baked in).
#   packaging/debian/build-deb.sh [version]
set -eu
here=$(cd "$(dirname "$0")" && pwd)
root="$here/../.."
ver="${1:-$(sed -n 's/^version = "\(.*\)"/\1/p' "$root/host/Cargo.toml" | head -1)}"
rel="$root/host/target/release"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
stage="$work/pkg"

install -Dm755 "$rel/displayswarm" "$rel/displayswarm-hostd" -t "$stage/usr/bin/"
install -Dm644 "$here/../displayswarm-hostd.service" -t "$stage/usr/lib/systemd/user/"
install -Dm644 "$here/../udev/70-displayswarm-aoa.rules" -t "$stage/usr/lib/udev/rules.d/"
install -Dm644 "$here/../displayswarm.desktop" -t "$stage/usr/share/applications/"
install -Dm644 "$root/NOTICE" "$stage/usr/share/doc/displayswarm/NOTICE"

# Dependencies come from the binaries' real shared-library needs. dpkg-shlibdeps
# refuses to run without a debian/control in its working directory, so give it a
# stub beside (not inside) the staged tree. If it fails the build fails: a guessed
# list would install and then not start.
mkdir "$work/debian"
printf 'Source: displayswarm\n\nPackage: displayswarm\nArchitecture: amd64\n' > "$work/debian/control"
shlibs=$(cd "$work" && dpkg-shlibdeps -O -e pkg/usr/bin/displayswarm -e pkg/usr/bin/displayswarm-hostd)
deps=$(printf '%s\n' "$shlibs" | sed -n 's/^shlibs:Depends=//p')
[ -n "$deps" ] || { echo "dpkg-shlibdeps reported no dependencies" >&2; exit 1; }
# Loaded at run time (dlopen) by the window toolkit and the capture code, so
# shlibdeps cannot see them; without libxkbcommon-x11 the window crashes on X11.
deps="$deps, libxkbcommon-x11-0, libx11-6, libx11-xcb1, libxcursor1, libxext6, libxfixes3"
deps="$deps, libxi6, libxrender1, libwayland-client0, libwayland-egl1, libegl1, libgl1"
mkdir -p "$stage/DEBIAN"
cat > "$stage/DEBIAN/control" <<CTL
Package: displayswarm
Version: $ver
Section: utils
Priority: optional
Architecture: amd64
Depends: $deps
Recommends: pipewire, xdg-desktop-portal
Maintainer: ARATAN <abhishekrat123@gmail.com>
Homepage: https://github.com/ratan00/DisplaySwarm
Description: Use an Android phone as a second display and input device
 Host for the DisplaySwarm Android client: virtual monitor, touch/pen input,
 audio and clipboard over USB or Wi-Fi. Enable the background service with
 systemctl --user enable --now displayswarm-hostd.
CTL
dpkg-deb --root-owner-group --build "$stage" "$root/displayswarm_${ver}_amd64.deb"
echo "built $root/displayswarm_${ver}_amd64.deb"
