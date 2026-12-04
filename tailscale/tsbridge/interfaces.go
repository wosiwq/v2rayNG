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
// net.Interfaces uses, so the Kotlin side hands us the same data it gets from
// java.net.NetworkInterface. netmon calls this getter instead of netlink.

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

// SetInterfacesJSON supplies the current interface list (JSON encoded by the
// Android layer) and registers the netmon interface getter on first use.
// It may be called repeatedly to refresh addresses after network changes.
func SetInterfacesJSON(payload string) {
	ifaceMu.Lock()
	ifaceDataJSON = strings.TrimSpace(payload)
	ifaceMu.Unlock()
	ifaceOnce.Do(func() {
		netmon.RegisterInterfaceGetter(interfacesFromJSON)
	})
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
