#!/usr/bin/env bash
# Builds V2rayNG/app/libs/libv2ray.aar with Xray (AndroidLibXrayLite) and the
# Tailscale bridge (tailscale/tsbridge) bound into a single gomobile AAR.
# Two gomobile AARs cannot coexist in one APK (each ships libgojni.so).
#
# Env:
#   GOMOBILE_TARGET  gomobile -target (default: android = all ABIs)
#   SKIP_GEO_ASSETS  1 = do not download geoip/geosite into the AAR assets
#   ANDROID_NDK_HOME / ANDROID_HOME must point to an installed NDK / SDK.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TS_VERSION="$(tr -d '[:space:]' < "$ROOT/tailscale/tailscale.version")"
OUT="${OUT:-$ROOT/V2rayNG/app/libs/libv2ray.aar}"
TARGET="${GOMOBILE_TARGET:-android}"

if [[ ! -f "$ROOT/AndroidLibXrayLite/go.mod" ]]; then
  echo "AndroidLibXrayLite submodule is empty; run: git submodule update --init --recursive" >&2
  exit 1
fi

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

rsync -a --exclude .git "$ROOT/AndroidLibXrayLite/" "$WORK/"
mkdir -p "$WORK/tsbridge"
find "$ROOT/tailscale/tsbridge" -maxdepth 1 -name '*.go' ! -name '*_test.go' -exec cp {} "$WORK/tsbridge/" \;

cd "$WORK"
go get "tailscale.com@$TS_VERSION"
go mod tidy

if [[ "${SKIP_GEO_ASSETS:-0}" != "1" ]]; then
  mkdir -p assets data
  bash gen_assets.sh download
  cp -v data/*.dat assets/
fi

go build ./ ./tsbridge
gomobile init
mkdir -p "$(dirname "$OUT")"
gomobile bind -v -target "$TARGET" -androidapi 24 -trimpath \
  -ldflags='-s -w -buildid= -checklinkname=0' \
  -o "$OUT" ./ ./tsbridge

echo "Xray: $(git -C "$ROOT/AndroidLibXrayLite" describe --tags --always 2>/dev/null || echo unknown)"
echo "Tailscale: $TS_VERSION"
ls -lh "$OUT"
