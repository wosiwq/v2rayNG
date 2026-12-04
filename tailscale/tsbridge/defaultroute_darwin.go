//go:build darwin

package tsbridge

import "tailscale.com/net/netmon"

func updateDefaultRoute(ifName, _ string) {
	netmon.UpdateLastKnownDefaultRouteInterface(ifName)
}
