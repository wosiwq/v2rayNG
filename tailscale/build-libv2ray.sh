#!/usr/bin/env bash
# Builds V2rayNG/app/libs/libv2ray.aar with Xray (AndroidLibXrayLite) and the
# Tailscale bridge (tailscale/tsbridge) bound into a single gomobile AAR.
# Two gomobile AARs cannot coexist in one APK (each ships libgojni.so).
#
# Env:
#   GOMOBILE_TARGET  gomobile -target (default: android = all ABIs)
#   SKIP_GEO_ASSETS  1 = do not download geoip/geosite into the AAR assets
#   TS_COMPAT        1104 = build against tailscale/tailscale-1.104.version, for
#                    tailnets whose peers still run 1.104 (some control servers
#                    break 1.104 <-> 1.106 handshakes)
#   ANDROID_NDK_HOME / ANDROID_HOME must point to an installed NDK / SDK.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TS_COMPAT="${TS_COMPAT:-}"
case "$TS_COMPAT" in
  "") TS_VERSION_FILE="$ROOT/tailscale/tailscale.version" ;;
  1104) TS_VERSION_FILE="$ROOT/tailscale/tailscale-1.104.version" ;;
  *) echo "unsupported TS_COMPAT=$TS_COMPAT" >&2; exit 1 ;;
esac
TS_VERSION="$(tr -d '[:space:]' < "$TS_VERSION_FILE")"
OUT="${OUT:-$ROOT/V2rayNG/app/libs/libv2ray.aar}"
TARGET="${GOMOBILE_TARGET:-android}"

# Omit logtail (required) and unused server/desktop/hardware features while
# preserving SOCKS5, DNS/MagicDNS, exit node usage, subnet route usage, ping,
# WatchIPNBus, netstack, and NAT traversal.
TS_TAGS="ts_omit_logtail,ts_omit_ssh,ts_omit_serve,ts_omit_taildrop,ts_omit_drive,ts_omit_webclient,ts_omit_kube,ts_omit_synology,ts_omit_aws,ts_omit_cloud,ts_omit_bird,ts_omit_dbus,ts_omit_sdnotify,ts_omit_systray,ts_omit_desktop_sessions,ts_omit_networkmanager,ts_omit_resolved,ts_omit_iptables,ts_omit_tpm,ts_omit_tap,ts_omit_wakeonlan,ts_omit_webbrowser,ts_omit_qrcodes,ts_omit_completion,ts_omit_completion_scripts,ts_omit_clientupdate,ts_omit_portlist,ts_omit_capture,ts_omit_advertiseexitnode,ts_omit_advertiseroutes,ts_omit_appconnectors,ts_omit_relayserver,ts_omit_acme"
if [[ "$TS_COMPAT" == "1104" ]]; then
  # tsnet in 1.104 still needs the serve and acme client code.
  TS_TAGS="${TS_TAGS/,ts_omit_serve/}"
  TS_TAGS="${TS_TAGS/,ts_omit_acme/},ts_compat_1104"
fi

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

go build -tags "$TS_TAGS" ./ ./tsbridge
gomobile init
mkdir -p "$(dirname "$OUT")"
gomobile bind -v -tags "$TS_TAGS" -target "$TARGET" -androidapi 24 -trimpath \
  -ldflags="-s -w -buildid= -checklinkname=0 -X tailscale.com/version.shortStamp=${TS_VERSION#v} -X tailscale.com/version.longStamp=${TS_VERSION#v}" \
  -o "$OUT" ./ ./tsbridge

echo "Xray: $(git -C "$ROOT/AndroidLibXrayLite" describe --tags --always 2>/dev/null || echo unknown)"
echo "Tailscale: $TS_VERSION"
echo "Tags: $TS_TAGS"
ls -lh "$OUT"
