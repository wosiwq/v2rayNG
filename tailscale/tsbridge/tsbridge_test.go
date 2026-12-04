package tsbridge

import (
	"testing"
	"time"
)

func TestBridgeLifecycle(t *testing.T) {
	b, err := NewBridge(t.TempDir(), "v2rayng-test", "")
	if err != nil {
		t.Fatal(err)
	}
	defer b.Stop()
	if err := b.Start(); err != nil {
		t.Fatal(err)
	}
	st, err := b.StatusJSON()
	if err != nil {
		t.Fatal(err)
	}
	t.Logf("status: %s", st)

	port, err := b.StartSocks(0)
	if err != nil {
		t.Fatal(err)
	}
	if port == 0 {
		t.Fatal("no socks port")
	}
	t.Logf("socks port %d", port)
	if got := b.SocksPort(); got != port {
		t.Fatalf("SocksPort=%d want %d", got, port)
	}
	dnsPort, err := b.StartDNS(0)
	if err != nil {
		t.Fatal(err)
	}
	t.Logf("dns port %d", dnsPort)
	if b.DNSPort() != dnsPort {
		t.Fatal("dns port mismatch")
	}
	time.Sleep(500 * time.Millisecond)
	b.StopDNS()
	b.StopSocks()
	if b.SocksPort() != 0 || b.DNSPort() != 0 {
		t.Fatal("listeners not stopped")
	}
	t.Logf("logs:\n%s", b.Logs())
}
