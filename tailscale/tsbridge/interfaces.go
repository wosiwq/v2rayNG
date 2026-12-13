package tsbridge

import (
	"encoding/json"
	"net"
	"net/netip"
	"strings"
	"sync"

	"tailscale.com/net/netmon"
)

// Android denies unprivileged app UIDs the netlink interface dump that Go's
// net.Interfaces uses, so the Kotlin side feeds java.net.NetworkInterface data
// into netmon via RegisterInterfaceGetter.

type ifaceAddrJSON struct {
	IP        string `json:"ip"`
	PrefixLen int    `json:"prefixLen"`
}

type ifaceJSON struct {
	Name      string          `json:"name"`
	Index     int             `json:"index"`
	MTU       int             `json:"mtu"`
	Up        bool            `json:"up"`
	Broadcast bool            `json:"broadcast"`
	Loopback  bool            `json:"loopback"`
	PointToPt bool            `json:"pointToPoint"`
	Multicast bool            `json:"multicast"`
	Addrs     []ifaceAddrJSON `json:"addrs"`
}

var (
	ifaceMu       sync.RWMutex
	ifaceDataJSON string
	ifaceOnce     sync.Once
)

// SetInterfacesJSON supplies the current interface snapshot encoded by Android
// and registers the netmon interface getter on first use.
func SetInterfacesJSON(payload string) {
	ifaceMu.Lock()
	ifaceDataJSON = strings.TrimSpace(payload)
	ifaceMu.Unlock()
	ifaceOnce.Do(func() {
		netmon.RegisterInterfaceGetter(interfacesFromJSON)
	})
}

// SetDefaultRoute updates netmon's last-known default route interface and gateway.
func SetDefaultRoute(ifName, gateway string) {
	updateDefaultRoute(strings.TrimSpace(ifName), strings.TrimSpace(gateway))
}

func interfacesFromJSON() ([]netmon.Interface, error) {
	ifaceMu.RLock()
	raw := ifaceDataJSON
	ifaceMu.RUnlock()
	if raw == "" {
		return nil, nil
	}
	var in []ifaceJSON
	if err := json.Unmarshal([]byte(raw), &in); err != nil {
		return nil, err
	}
	out := make([]netmon.Interface, 0, len(in))
	for _, item := range in {
		if item.Name == "" {
			continue
		}
		nif := netmon.Interface{
			Interface: &net.Interface{
				Name:  item.Name,
				Index: item.Index,
				MTU:   item.MTU,
			},
			AltAddrs: []net.Addr{},
		}
		if item.Up {
			nif.Flags |= net.FlagUp
		}
		if item.Broadcast {
			nif.Flags |= net.FlagBroadcast
		}
		if item.Loopback {
			nif.Flags |= net.FlagLoopback
		}
		if item.PointToPt {
			nif.Flags |= net.FlagPointToPoint
		}
		if item.Multicast {
			nif.Flags |= net.FlagMulticast
		}
		for _, a := range item.Addrs {
			if na, err := (addrJSON(a)).netAddr(); err == nil {
				nif.AltAddrs = append(nif.AltAddrs, na)
			}
		}
		out = append(out, nif)
	}
	return out, nil
}

type addrJSON ifaceAddrJSON

func (a addrJSON) netAddr() (net.Addr, error) {
	na, err := netip.ParseAddr(a.IP)
	if err != nil {
		return nil, err
	}
	zone := na.Zone()
	ip := net.IP(na.AsSlice())
	if zone != "" {
		return &net.IPAddr{IP: ip, Zone: zone}, nil
	}
	bits := 128
	if na.Is4() {
		bits = 32
	}
	if a.PrefixLen < 0 || a.PrefixLen > bits {
		return &net.IPAddr{IP: ip}, nil
	}
	return &net.IPNet{IP: ip, Mask: net.CIDRMask(a.PrefixLen, bits)}, nil
}
