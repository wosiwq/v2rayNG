//go:build ts_compat_1104

package tsbridge

import (
	"context"
	"fmt"
	"net"
	"net/netip"
	"strings"

	"golang.org/x/net/dns/dnsmessage"
	"tailscale.com/client/local"
	"tailscale.com/tsnet"
)

// lookupIP resolves host through localapi QueryDNS, trying the MagicDNS
// suffix first for single-label names. tsnet.Server.LookupIP first shipped in
// Tailscale 1.106; delete this file together with the 1.104 build.
func (b *Bridge) lookupIP(ctx context.Context, _ *tsnet.Server, lc *local.Client, network, host string) ([]netip.Addr, error) {
	host = strings.TrimSuffix(strings.TrimSpace(host), ".")
	if ip, err := netip.ParseAddr(host); err == nil {
		return []netip.Addr{ip.Unmap()}, nil
	}
	names := []string{host}
	if !strings.Contains(host, ".") {
		if sfx := strings.Trim(b.currentPolicy().magicDNSSuffix, "."); sfx != "" {
			names = []string{host + "." + sfx, host}
		}
	}
	queryTypes := []string{"A", "AAAA"}
	switch network {
	case "ip4":
		queryTypes = []string{"A"}
	case "ip6":
		queryTypes = []string{"AAAA"}
	}

	var lastErr error
	for _, name := range names {
		var ips []netip.Addr
		for _, qt := range queryTypes {
			raw, _, err := lc.QueryDNS(ctx, name+".", qt)
			if err != nil {
				lastErr = err
				continue
			}
			var msg dnsmessage.Message
			if err := msg.Unpack(raw); err != nil {
				lastErr = err
				continue
			}
			if rc := msg.Header.RCode; rc != dnsmessage.RCodeSuccess && rc != dnsmessage.RCodeNameError {
				lastErr = fmt.Errorf("dns %s %s: %v", name, qt, rc)
				continue
			}
			for _, ans := range msg.Answers {
				switch r := ans.Body.(type) {
				case *dnsmessage.AResource:
					ips = append(ips, netip.AddrFrom4(r.A))
				case *dnsmessage.AAAAResource:
					ips = append(ips, netip.AddrFrom16(r.AAAA).Unmap())
				}
			}
		}
		if len(ips) > 0 {
			return ips, nil
		}
	}
	if lastErr != nil {
		return nil, lastErr
	}
	return nil, &net.DNSError{Err: "no such host", Name: host, IsNotFound: true}
}
