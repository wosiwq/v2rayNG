//go:build !ts_compat_1104

package tsbridge

import (
	"context"
	"net/netip"

	"tailscale.com/client/local"
	"tailscale.com/tsnet"
)

// lookupIP resolves host with the tailnet's DNS policy.
func (b *Bridge) lookupIP(ctx context.Context, srv *tsnet.Server, _ *local.Client, network, host string) ([]netip.Addr, error) {
	return srv.LookupIP(ctx, network, host)
}
