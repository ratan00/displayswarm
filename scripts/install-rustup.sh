#!/bin/sh
# Installs rustup and one toolchain from a pinned rustup-init whose checksum is
# verified, so a release build never runs a script fetched on the spot.
#   scripts/install-rustup.sh TOOLCHAIN
# To move to a newer rustup, change both lines below; the checksum is published
# next to the binary as rustup-init.sha256.
set -eu
toolchain="${1:?usage: install-rustup.sh TOOLCHAIN}"
version=1.29.4
sha256=dd881cd289f588cae10e098b675fe77e2dc66cba7246a2ef2381f33a0f363c13

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
curl --proto '=https' --tlsv1.2 -sSfL -o "$tmp/rustup-init" \
    "https://static.rust-lang.org/rustup/archive/$version/x86_64-unknown-linux-gnu/rustup-init"
echo "$sha256  $tmp/rustup-init" | sha256sum -c -
chmod +x "$tmp/rustup-init"
"$tmp/rustup-init" -y --profile minimal --default-toolchain "$toolchain"
