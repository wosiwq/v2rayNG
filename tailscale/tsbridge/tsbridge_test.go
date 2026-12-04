package tsbridge

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/netip"
	"os"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/net/socks5"
	"tailscale.com/tailcfg"
	"tailscale.com/tsnet"
	"tailscale.com/types/key"
)

func TestSocks5Auth(t *testing.T) {
	echoLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer echoLn.Close()
	go func() {
		for {
			c, err := echoLn.Accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				_, _ = io.Copy(conn, conn)
			}(c)
		}
	}()

	socksLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer socksLn.Close()

	srv := &socks5.Server{
		Username: "user-abc",
		Password: "pass-xyz",
		Dialer: func(ctx context.Context, network, addr string) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(ctx, network, addr)
		},
	}
	go func() { _ = srv.Serve(socksLn) }()

	addr := socksLn.Addr().String()

	t.Run("rejects no-auth client", func(t *testing.T) {
		c, err := net.DialTimeout("tcp", addr, 2*time.Second)
		if err != nil {
			t.Fatal(err)
		}
		defer c.Close()
		_ = c.SetDeadline(time.Now().Add(2 * time.Second))
		if _, err := c.Write([]byte{0x05, 0x01, 0x00}); err != nil {
			t.Fatal(err)
		}
		var rep [2]byte
		if _, err := io.ReadFull(c, rep[:]); err != nil {
			t.Fatal(err)
		}
		if rep != [2]byte{0x05, 0xFF} {
			t.Fatalf("got method reply %x, want 05ff", rep)
		}
	})

	t.Run("rejects wrong password", func(t *testing.T) {
		c, err := net.DialTimeout("tcp", addr, 2*time.Second)
		if err != nil {
			t.Fatal(err)
		}
		defer c.Close()
		_ = c.SetDeadline(time.Now().Add(2 * time.Second))
		if _, err := c.Write([]byte{0x05, 0x01, 0x02}); err != nil {
			t.Fatal(err)
		}
		var rep [2]byte
		if _, err := io.ReadFull(c, rep[:]); err != nil {
			t.Fatal(err)
		}
		if rep != [2]byte{0x05, 0x02} {
			t.Fatalf("got method reply %x, want 0502", rep)
		}
		auth := []byte{0x01, byte(len("user-abc"))}
		auth = append(auth, "user-abc"...)
		auth = append(auth, byte(len("wrong")))
		auth = append(auth, "wrong"...)
		if _, err := c.Write(auth); err != nil {
			t.Fatal(err)
		}
		var authRep [2]byte
		if _, err := io.ReadFull(c, authRep[:]); err != nil {
			t.Fatal(err)
		}
		if authRep[1] == 0 {
			t.Fatalf("expected auth failure, got %x", authRep)
		}
	})

	t.Run("accepts valid credentials and tunnels traffic", func(t *testing.T) {
		c, err := net.DialTimeout("tcp", addr, 2*time.Second)
		if err != nil {
			t.Fatal(err)
		}
		defer c.Close()
		_ = c.SetDeadline(time.Now().Add(3 * time.Second))
		if _, err := c.Write([]byte{0x05, 0x01, 0x02}); err != nil {
			t.Fatal(err)
		}
		var rep [2]byte
		if _, err := io.ReadFull(c, rep[:]); err != nil {
			t.Fatal(err)
		}
		if rep != [2]byte{0x05, 0x02} {
			t.Fatalf("got method reply %x, want 0502", rep)
		}
		auth := []byte{0x01, byte(len("user-abc"))}
		auth = append(auth, "user-abc"...)
		auth = append(auth, byte(len("pass-xyz")))
		auth = append(auth, "pass-xyz"...)
		if _, err := c.Write(auth); err != nil {
			t.Fatal(err)
		}
		var authRep [2]byte
		if _, err := io.ReadFull(c, authRep[:]); err != nil {
			t.Fatal(err)
		}
		if authRep != [2]byte{0x01, 0x00} {
			t.Fatalf("expected auth success 0100, got %x", authRep)
		}

		echoPort := uint16(echoLn.Addr().(*net.TCPAddr).Port)
		req := []byte{0x05, 0x01, 0x00, 0x01, 127, 0, 0, 1, byte(echoPort >> 8), byte(echoPort)}
		if _, err := c.Write(req); err != nil {
			t.Fatal(err)
		}
		var connRep [10]byte
		if _, err := io.ReadFull(c, connRep[:]); err != nil {
			t.Fatal(err)
		}
		if connRep[1] != 0x00 {
			t.Fatalf("CONNECT failed with reply code %d", connRep[1])
		}
		payload := []byte("hello-tailnet")
		if _, err := c.Write(payload); err != nil {
			t.Fatal(err)
		}
		got := make([]byte, len(payload))
		if _, err := io.ReadFull(c, got); err != nil {
			t.Fatal(err)
		}
		if !bytes.Equal(got, payload) {
			t.Fatalf("echo got %q want %q", got, payload)
		}
	})
}

func TestExitNodeDialPolicy(t *testing.T) {
	subnet := netip.MustParsePrefix("10.20.30.0/24")
	defaultV4 := netip.MustParsePrefix("0.0.0.0/0")
	defaultV6 := netip.MustParsePrefix("::/0")

	baseOffline := exitNodePolicy{
		exitNodeID:      "n-exit-1",
		exitNodeOnline:  false,
		acceptRoutes:    true,
		acceptedSubnets: []netip.Prefix{subnet, defaultV4, defaultV6},
		magicDNSSuffix:  "tail1234.ts.net",
		tailnetHosts:    map[string]struct{}{"nas": {}, "nas.tail1234.ts.net": {}},
	}

	t.Run("allows all targets when no exit node selected", func(t *testing.T) {
		p := exitNodePolicy{exitNodeID: "", exitNodeOnline: false}
		for _, host := range []string{"1.1.1.1", "2606:4700:4700::1111", "example.com"} {
			needResolve, err := checkExitNodeDial(p, host)
			if err != nil || needResolve {
				t.Fatalf("host %s: got needResolve=%v err=%v, want false, nil", host, needResolve, err)
			}
		}
	})

	t.Run("allows all targets when exit node is online", func(t *testing.T) {
		p := baseOffline
		p.exitNodeOnline = true
		for _, host := range []string{"1.1.1.1", "example.com"} {
			needResolve, err := checkExitNodeDial(p, host)
			if err != nil || needResolve {
				t.Fatalf("host %s: got needResolve=%v err=%v, want false, nil", host, needResolve, err)
			}
		}
	})

	t.Run("offline exit node allows tailnet and accepted subnet IPs only", func(t *testing.T) {
		allowed := []string{
			"100.64.0.1",
			"100.100.100.100",
			"100.127.255.254",
			"fd7a:115c:a1e0::1",
			"10.20.30.42",
		}
		for _, ip := range allowed {
			needResolve, err := checkExitNodeDial(baseOffline, ip)
			if err != nil || needResolve {
				t.Fatalf("allowed IP %s: got needResolve=%v err=%v, want false, nil", ip, needResolve, err)
			}
		}

		blocked := []string{
			"1.1.1.1",
			"8.8.8.8",
			"192.168.1.1",
			"10.20.31.1",
			"2606:4700:4700::1111",
		}
		for _, ip := range blocked {
			_, err := checkExitNodeDial(baseOffline, ip)
			if !errors.Is(err, errExitNodeUnavailable) {
				t.Fatalf("blocked IP %s: got err=%v, want errExitNodeUnavailable", ip, err)
			}
		}
	})

	t.Run("offline exit node blocks subnet IP when acceptRoutes is false", func(t *testing.T) {
		p := baseOffline
		p.acceptRoutes = false
		if _, err := checkExitNodeDial(p, "10.20.30.42"); !errors.Is(err, errExitNodeUnavailable) {
			t.Fatalf("got %v, want errExitNodeUnavailable", err)
		}
		if _, err := checkExitNodeDial(p, "example.com"); !errors.Is(err, errExitNodeUnavailable) {
			t.Fatalf("got %v, want errExitNodeUnavailable", err)
		}
		needResolve, err := checkExitNodeDial(p, "nas.tail1234.ts.net")
		if err != nil || !needResolve {
			t.Fatalf("magicdns host: got needResolve=%v err=%v, want true, nil", needResolve, err)
		}
	})
}

func TestExitNodeStateUsesPeerOnline(t *testing.T) {
	exitKey := key.NewNode().Public()
	st := &ipnstate.Status{
		BackendState: "Running",
		// The netmap still reports the exit node online after its peer went offline.
		ExitNodeStatus: &ipnstate.ExitNodeStatus{ID: "n-exit", Online: true},
		Peer: map[key.NodePublic]*ipnstate.PeerStatus{
			exitKey: {ID: tailcfg.StableNodeID("n-exit"), Online: false},
		},
	}
	if id, online := exitNodeState(st); id != "n-exit" || online {
		t.Fatalf("offline peer: got (%q, %v), want (n-exit, false)", id, online)
	}
	st.Peer[exitKey].Online = true
	if _, online := exitNodeState(st); !online {
		t.Fatal("online peer: got offline")
	}
	st.BackendState = "Starting"
	if _, online := exitNodeState(st); online {
		t.Fatal("not running: got online")
	}
	if id, online := exitNodeState(&ipnstate.Status{BackendState: "Running"}); id != "" || online {
		t.Fatalf("no exit node: got (%q, %v)", id, online)
	}
}

func TestDNSMessageConstruction(t *testing.T) {
	t.Run("dnsTypeString maps without Type prefix", func(t *testing.T) {
		cases := map[dnsmessage.Type]string{
			dnsmessage.TypeA:     "A",
			dnsmessage.TypeAAAA:  "AAAA",
			dnsmessage.TypeCNAME: "CNAME",
			dnsmessage.TypeTXT:   "TXT",
			dnsmessage.TypeSRV:   "SRV",
			dnsmessage.TypeMX:    "MX",
			dnsmessage.TypePTR:   "PTR",
		}
		for typ, want := range cases {
			got, ok := dnsTypeString(typ)
			if !ok || got != want {
				t.Fatalf("dnsTypeString(%v) = (%q, %v), want (%q, true)", typ, got, ok, want)
			}
		}
		if got, ok := dnsTypeString(dnsmessage.Type(65)); ok || got != "" {
			t.Fatalf("unsupported type 65 got (%q, %v), want (\"\", false)", got, ok)
		}
	})

	qName := dnsmessage.MustNewName("nas.tail1234.ts.net.")
	req := dnsmessage.Message{
		Header: dnsmessage.Header{
			ID:               0xBEEF,
			RecursionDesired: true,
		},
		Questions: []dnsmessage.Question{{
			Name:  qName,
			Type:  dnsmessage.TypeA,
			Class: dnsmessage.ClassINET,
		}},
	}

	t.Run("rewriteDNSResponse restores request ID and Question", func(t *testing.T) {
		upstream := dnsmessage.Message{
			Header: dnsmessage.Header{
				ID:       0x1234,
				Response: true,
				RCode:    dnsmessage.RCodeSuccess,
			},
			Answers: []dnsmessage.Resource{{
				Header: dnsmessage.ResourceHeader{
					Name:  qName,
					Type:  dnsmessage.TypeA,
					Class: dnsmessage.ClassINET,
					TTL:   60,
				},
				Body: &dnsmessage.AResource{A: [4]byte{100, 64, 0, 2}},
			}},
		}
		raw, err := upstream.Pack()
		if err != nil {
			t.Fatal(err)
		}
		gotBytes, err := rewriteDNSResponse(raw, req)
		if err != nil {
			t.Fatal(err)
		}
		if binary.BigEndian.Uint16(gotBytes[:2]) != 0xBEEF {
			t.Fatalf("wire ID = 0x%x, want 0xBEEF", binary.BigEndian.Uint16(gotBytes[:2]))
		}
		var parsed dnsmessage.Message
		if err := parsed.Unpack(gotBytes); err != nil {
			t.Fatal(err)
		}
		if parsed.Header.ID != 0xBEEF || !parsed.Header.Response {
			t.Fatalf("unexpected header: %+v", parsed.Header)
		}
		if len(parsed.Questions) != 1 || parsed.Questions[0].Name != qName {
			t.Fatalf("questions not preserved: %+v", parsed.Questions)
		}
		if len(parsed.Answers) != 1 {
			t.Fatalf("answers count = %d, want 1", len(parsed.Answers))
		}
	})

	t.Run("packAddressAnswer distinguishes A hit, NODATA, NXDOMAIN", func(t *testing.T) {
		v4Only := []netip.Addr{netip.MustParseAddr("100.64.0.9")}

		hitRaw := packAddressAnswer(req, req.Questions[0], v4Only)
		var hit dnsmessage.Message
		if err := hit.Unpack(hitRaw); err != nil {
			t.Fatal(err)
		}
		if hit.Header.ID != 0xBEEF || hit.Header.RCode != dnsmessage.RCodeSuccess || len(hit.Answers) != 1 || len(hit.Questions) != 1 {
			t.Fatalf("unexpected A hit: %+v", hit)
		}

		reqAAAA := req
		reqAAAA.Questions = []dnsmessage.Question{{
			Name:  qName,
			Type:  dnsmessage.TypeAAAA,
			Class: dnsmessage.ClassINET,
		}}
		nodataRaw := packAddressAnswer(reqAAAA, reqAAAA.Questions[0], v4Only)
		var nodata dnsmessage.Message
		if err := nodata.Unpack(nodataRaw); err != nil {
			t.Fatal(err)
		}
		if nodata.Header.RCode != dnsmessage.RCodeSuccess || len(nodata.Answers) != 0 || len(nodata.Questions) != 1 {
			t.Fatalf("expected NODATA with question preserved, got: %+v", nodata)
		}

		nxRaw := packAddressAnswer(req, req.Questions[0], nil)
		var nx dnsmessage.Message
		if err := nx.Unpack(nxRaw); err != nil {
			t.Fatal(err)
		}
		if nx.Header.RCode != dnsmessage.RCodeNameError || len(nx.Answers) != 0 || len(nx.Questions) != 1 {
			t.Fatalf("expected NXDOMAIN with question preserved, got: %+v", nx)
		}

		sfRaw := buildDNSReply(req, dnsmessage.RCodeServerFailure, nil)
		var sf dnsmessage.Message
		if err := sf.Unpack(sfRaw); err != nil {
			t.Fatal(err)
		}
		if sf.Header.RCode != dnsmessage.RCodeServerFailure || len(sf.Questions) != 1 {
			t.Fatalf("expected SERVFAIL with question preserved, got: %+v", sf)
		}
	})
}

func TestRingLog(t *testing.T) {
	r := newRingLog(3)
	r.append("a")
	r.append("b")
	r.append("c")
	r.append("d")
	if got := r.snapshot(); got != "b\nc\nd" {
		t.Fatalf("got %q want %q", got, "b\nc\nd")
	}
	r.clear()
	if got := r.snapshot(); got != "" {
		t.Fatalf("after clear got %q want empty", got)
	}
}

func TestEnsureEnvDirsPreservesTMPDIR(t *testing.T) {
	dir := t.TempDir()
	origTmp := os.Getenv("TMPDIR")
	t.Setenv("TMPDIR", "/keep/existing/tmp")
	t.Setenv("HOME", "/keep/existing/home")
	t.Setenv("XDG_CACHE_HOME", "")

	ensureEnvDirs(dir)

	if got := os.Getenv("TMPDIR"); got != "/keep/existing/tmp" {
		t.Fatalf("TMPDIR was mutated to %q (orig %q)", got, origTmp)
	}
	if got := os.Getenv("HOME"); got != "/keep/existing/home" {
		t.Fatalf("HOME was overwritten to %q", got)
	}
	if got := os.Getenv("XDG_CACHE_HOME"); !strings.HasPrefix(got, dir) {
		t.Fatalf("XDG_CACHE_HOME = %q, want prefix %q", got, dir)
	}
}

func TestPortInUseAndNoImplicitStart(t *testing.T) {
	occupied, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer occupied.Close()
	port := occupied.Addr().(*net.TCPAddr).Port

	cfg := NewConfig()
	cfg.DataDir = t.TempDir()
	cfg.Hostname = "v2rayng-port-test"
	cfg.SocksPort = port
	cfg.DNSPort = 0

	b, err := NewBridge(cfg)
	if err != nil {
		t.Fatal(err)
	}
	if err := b.SetExitNode("n1"); !errors.Is(err, errNotStarted) {
		t.Fatalf("SetExitNode before Start = %v, want errNotStarted", err)
	}
	if err := b.SetAcceptRoutes(true); !errors.Is(err, errNotStarted) {
		t.Fatalf("SetAcceptRoutes before Start = %v, want errNotStarted", err)
	}
	if b.IsRunning() {
		t.Fatal("SetExitNode/SetAcceptRoutes must not implicitly start bridge")
	}

	err = b.Start()
	if err == nil || !strings.Contains(err.Error(), portInUseTag) {
		t.Fatalf("Start on occupied socks port = %v, want %q", err, portInUseTag)
	}
	if b.IsRunning() {
		t.Fatal("failed Start must clean up and leave bridge stopped")
	}
}

type callbackFunc func(string)

func (f callbackFunc) OnState(s string) { f(s) }

func TestBridgeLifecycleAndWatchIPNBus(t *testing.T) {
	cfg := NewConfig()
	cfg.DataDir = t.TempDir()
	cfg.Hostname = "v2rayng-test"
	cfg.SocksPort = 0
	cfg.SocksUser = "u1"
	cfg.SocksPass = "p1"
	cfg.DNSPort = 0

	b, err := NewBridge(cfg)
	if err != nil {
		t.Fatal(err)
	}
	defer b.Stop()

	var received atomic.Int32
	gotState := make(chan BridgeState, 4)
	b.SetStateCallback(callbackFunc(func(raw string) {
		var st BridgeState
		if err := json.Unmarshal([]byte(raw), &st); err == nil {
			if received.Add(1) == 1 {
				gotState <- st
			}
		}
	}))

	if err := b.Start(); err != nil {
		t.Fatal(err)
	}
	if b.SocksPort() == 0 || b.DNSPort() == 0 {
		t.Fatalf("expected bound ports, got socks=%d dns=%d", b.SocksPort(), b.DNSPort())
	}
	if b.Version() == "" {
		t.Fatal("Version() is empty")
	}

	select {
	case st := <-gotState:
		if st.BackendState == "" {
			t.Fatalf("empty BackendState in pushed state: %+v", st)
		}
		if st.Version == "" {
			t.Fatalf("empty Version in pushed state: %+v", st)
		}
	case <-time.After(8 * time.Second):
		t.Fatal("timed out waiting for WatchIPNBus callback")
	}

	if err := b.Stop(); err != nil {
		t.Fatal(err)
	}
	if b.IsRunning() || b.SocksPort() != 0 || b.DNSPort() != 0 {
		t.Fatalf("bridge not cleanly stopped: running=%v socks=%d dns=%d", b.IsRunning(), b.SocksPort(), b.DNSPort())
	}
}

func TestBridgeStartFailureClosesServer(t *testing.T) {
	cfg := NewConfig()
	cfg.DataDir = t.TempDir()
	cfg.Hostname = "v2rayng-fail-start"

	b, err := NewBridge(cfg)
	if err != nil {
		t.Fatal(err)
	}

	boom := errors.New("synthetic start failure")
	var closed atomic.Int32
	b.startServerFn = func(*tsnet.Server) error {
		return boom
	}
	b.closeServerFn = func(*tsnet.Server) error {
		closed.Add(1)
		return nil
	}

	if err := b.Start(); !errors.Is(err, boom) {
		t.Fatalf("Start() = %v, want %v", err, boom)
	}
	if closed.Load() != 1 {
		t.Fatalf("closeServer called %d times, want 1", closed.Load())
	}
	if b.IsRunning() {
		t.Fatal("bridge should not be running after Start failure")
	}
}

func TestBridgeStopCancelsInFlightStart(t *testing.T) {
	cfg := NewConfig()
	cfg.DataDir = t.TempDir()
	cfg.Hostname = "v2rayng-cancel-start"

	b, err := NewBridge(cfg)
	if err != nil {
		t.Fatal(err)
	}

	inStart := make(chan struct{})
	releaseStart := make(chan struct{})
	startReturned := atomic.Bool{}
	closedCh := make(chan struct{}, 1)
	var closeBeforeStartReturn atomic.Bool

	b.startServerFn = func(*tsnet.Server) error {
		close(inStart)
		<-releaseStart
		startReturned.Store(true)
		return nil
	}
	b.closeServerFn = func(*tsnet.Server) error {
		if !startReturned.Load() {
			closeBeforeStartReturn.Store(true)
		}
		closedCh <- struct{}{}
		return nil
	}

	startErrCh := make(chan error, 1)
	go func() {
		startErrCh <- b.Start()
	}()

	select {
	case <-inStart:
	case <-time.After(3 * time.Second):
		t.Fatal("timed out waiting for Start to enter startServer")
	}

	stopDone := make(chan error, 1)
	go func() {
		stopDone <- b.Stop()
	}()

	select {
	case err := <-startErrCh:
		if !errors.Is(err, context.Canceled) {
			t.Fatalf("Start() after Stop() = %v, want context.Canceled", err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("Start() was not interrupted by Stop()")
	}

	select {
	case err := <-stopDone:
		if err != nil {
			t.Fatalf("Stop() = %v, want nil", err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("Stop() blocked on in-flight Start()")
	}

	close(releaseStart)

	select {
	case <-closedCh:
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for deferred server Close after Start returned")
	}
	if closeBeforeStartReturn.Load() {
		t.Fatal("Close ran concurrently with Start")
	}
	if b.IsRunning() {
		t.Fatal("bridge should not be running after cancelled Start")
	}
}
