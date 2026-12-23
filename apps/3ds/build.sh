#!/bin/sh
# Builds Playd for the 3DS: out/Playd.3dsx (Homebrew Launcher) and out/Playd.cia (install with FBI).
#   apps/3ds/build.sh          build both
#   apps/3ds/build.sh test     the portable tests on the Mac (cargo test)
# Needs devkitPro (devkitARM, libctru, 3dsxtool, smdhtool) in /opt/devkitpro, rustup and cargo-3ds 0.1.5.
# makerom and bannertool are downloaded once into apps/3ds/tools/ (gitignored) and checked against the hashes below.
set -eu
cd "$(dirname "$0")"

export DEVKITPRO="${DEVKITPRO:-/opt/devkitpro}"
export DEVKITARM="${DEVKITARM:-$DEVKITPRO/devkitARM}"
export PATH="$DEVKITPRO/tools/bin:$DEVKITARM/bin:$PATH"

if [ "${1:-}" = test ]; then
  exec cargo test
fi

MAKEROM_URL=https://github.com/3DSGuy/Project_CTR/releases/download/makerom-v0.19.0/makerom-v0.19.0-macos_arm64.zip
MAKEROM_SHA=ea222647bf362d1aa0d8b7570dc65e7968ce6b3d7b103e9cc815a99698d930e0
# bannertool 1.2.2 (it prints v1.2.1); only an x86_64 macOS build exists, so it runs under Rosetta.
BANNERTOOL_URL=https://github.com/Epicpkmn11/bannertool/releases/download/v1.2.2/bannertool.zip
BANNERTOOL_SHA=e4259c08fe8944ebadd5f4b96f9a8603e5427338074cfc46323fbbc3410d51ed

fetch() { # url sha256 zip-member dest
  [ -x "$4" ] && return 0
  dir=$(mktemp -d)
  curl -fsSL -o "$dir/t.zip" "$1"
  echo "$2  $dir/t.zip" | shasum -a 256 -c - >/dev/null || { echo "checksum mismatch: $1" >&2; exit 1; }
  unzip -q -o "$dir/t.zip" "$3" -d "$dir/x"
  mkdir -p tools
  mv "$dir/x/$3" "$4"
  chmod +x "$4"
  rm -rf "$dir"
}
fetch "$MAKEROM_URL" "$MAKEROM_SHA" makerom tools/makerom
fetch "$BANNERTOOL_URL" "$BANNERTOOL_SHA" mac-x86_64/bannertool tools/bannertool

cargo 3ds build --release

version=$(sed -n 's/^version = "\([0-9]*\)\.\([0-9]*\)\.\([0-9]*\)"$/\1 \2 \3/p' Cargo.toml | head -n 1)
set -- $version
release=target/armv6k-nintendo-3ds/release
mkdir -p out
cp "$release/Playd.3dsx" out/Playd.3dsx
tools/bannertool makebanner -i meta/banner.png -a meta/banner.wav -o out/banner.bnr >/dev/null
tools/makerom -f cia -o out/Playd.cia -target t -exefslogo -rsf meta/playd.rsf \
  -elf "$release/Playd.elf" -icon "$release/Playd.smdh" -banner out/banner.bnr \
  -major "$1" -minor "$2" -micro "$3"

ls -l out/Playd.3dsx out/Playd.cia
