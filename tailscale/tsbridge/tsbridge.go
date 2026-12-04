// Package tsbridge embeds a userspace Tailscale node (tsnet) into the
// v2rayNG app. It exposes:
//
//   - login / logout and status (including the peer/device list)
//   - a loopback SOCKS5 server (TCP + UDP) whose dials go through the tailnet
//   - a loopback DNS server that answers MagicDNS and split-DNS queries
//   - exit node and subnet-route (RouteAll) controls
//
// The Android VpnService is owned by v2rayNG; Tailscale does not create its
// own TUN here. Xray routes tailnet destinations (100.64.0.0/10,
// fd7a:115c:a1e0::/48, *.ts.net) to the SOCKS5 listener below.
package tsbridge

import (
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"tailscale.com/client/local"
	"tailscale.com/ipn"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/ipn/store"
	"tailscale.com/tailcfg"
	"tailscale.com/tsnet"
	"tailscale.com/version"
)

const (
	dialTimeout    = 20 * time.Second
	statusTimeout  = 8 * time.Second
	loginWaitLimit = 15 * time.Second
	maxLogLines    = 800
)

// Bridge is a gomobile-friendly wrapper around a tsnet.Server.
type Bridge struct {
	mu         sync.Mutex
	dir        string
	hostname   string
	authKey    string
	controlURL string
	srv        *tsnet.Server
	lc         *local.Client
	ctx        context.Context
	cancel     context.CancelFunc

	socksLn   net.Listener
	socksPort int
	dnsUDP    net.PacketConn
	dnsTCP    net.Listener
	dnsPort   int

	logMu  sync.Mutex
	logBuf []string
}

// NewBridge creates a bridge that stores its node state in dataDir.
// hostname is the device name shown in the Tailscale admin console.
func NewBridge(dataDir, hostname, authKey string) (*Bridge, error) {
	if strings.TrimSpace(dataDir) == "" {
		return nil, errors.New("dataDir is required")
	}
	if hostname == "" {
		hostname = "android"
	}
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		return nil, fmt.Errorf("create state dir: %w", err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	return &Bridge{
		dir:      dataDir,
		hostname: sanitizeHostname(hostname),
		authKey:  strings.TrimSpace(authKey),
		ctx:      ctx,
		cancel:   cancel,
	}, nil
}

func sanitizeHostname(h string) string {
	h = strings.TrimSpace(h)
	var b strings.Builder
	for _, r := range h {
		switch {
		case r >= 'a' && r <= 'z', r >= 'A' && r <= 'Z', r >= '0' && r <= '9', r == '-':
			b.WriteRune(r)
		case r == ' ' || r == '_' || r == '.':
			b.WriteByte('-')
		}
	}
	out := strings.Trim(b.String(), "-")
	if out == "" {
		out = "android"
	}
	if len(out) > 63 {
		out = out[:63]
	}
	return out
}

func (b *Bridge) addLog(format string, args ...any) {
	line := fmt.Sprintf(format, args...)
	b.logMu.Lock()
	b.logBuf = append(b.logBuf, time.Now().Format("15:04:05")+" "+line)
	if len(b.logBuf) > maxLogLines {
		b.logBuf = b.logBuf[len(b.logBuf)-maxLogLines:]
	}
	b.logMu.Unlock()
	if debugEnabled() {
		log.Printf("tsbridge: %s", line)
	}
}

func debugEnabled() bool {
	return os.Getenv("TSBRIDGE_DEBUG") == "1"
}

// Logs returns recent bridge logs for display in the app.
func (b *Bridge) Logs() string {
	b.logMu.Lock()
	defer b.logMu.Unlock()
	return strings.Join(b.logBuf, "\n")
}

// ClearLogs drops the in-memory log buffer.
func (b *Bridge) ClearLogs() {
	b.logMu.Lock()
	b.logBuf = nil
	b.logMu.Unlock()
}

// SetControlURL points the node at a self-hosted control server (Headscale).
// It must be called before Start; an empty value uses Tailscale's default.
func (b *Bridge) SetControlURL(url string) {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.controlURL = strings.TrimSpace(url)
}

// Start brings the tsnet backend up. It is safe to call repeatedly.
func (b *Bridge) Start() error {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.startLocked()
}

func (b *Bridge) startLocked() error {
	if b.srv != nil {
		return nil
	}
	var st ipn.StateStore
	if s, err := store.NewFileStore(b.addLog, filepath.Join(b.dir, "tailscaled.state")); err == nil {
		st = s
	} else {
		b.addLog("state store fallback: %v", err)
	}
	s := &tsnet.Server{
		Dir:        b.dir,
		Store:      st,
		Hostname:   b.hostname,
		AuthKey:    b.authKey,
		ControlURL: b.controlURL,
		Logf:       b.addLog,
		UserLogf:   b.addLog,
	}
	// Android apps have no HOME/cache dirs that Tailscale's log policy can
	// use; without this logpolicy panics looking for a state directory.
	_ = os.Setenv("TS_LOGS_DIR", b.dir)
	_ = os.Setenv("TMPDIR", b.dir)
	if err := s.Start(); err != nil {
		b.addLog("tsnet start failed: %v", err)
		return err
	}
	lc, err := s.LocalClient()
	if err != nil {
		s.Close()
		b.addLog("local client failed: %v", err)
		return err
	}
	b.srv = s
	b.lc = lc
	b.addLog("tsnet started (hostname=%s)", b.hostname)
	return nil
}

// Stop shuts down the SOCKS/DNS listeners and the tailnet backend.
func (b *Bridge) Stop() error {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.stopSocksLocked()
	b.stopDNSLocked()
	if b.srv != nil {
		err := b.srv.Close()
		b.srv = nil
		b.lc = nil
		b.addLog("tsnet stopped")
		return err
	}
	return nil
}

// IsRunning reports whether the tailnet backend is up.
func (b *Bridge) IsRunning() bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.srv != nil
}

// StatusJSON returns the full ipnstate.Status JSON, including peers.
func (b *Bridge) StatusJSON() (string, error) {
	b.mu.Lock()
	lc, srv := b.lc, b.srv
	b.mu.Unlock()
	if srv == nil || lc == nil {
		return `{"BackendState":"Stopped","Peer":{}}`, nil
	}
	ctx, cancel := context.WithTimeout(b.ctx, statusTimeout)
	defer cancel()
	st, err := lc.Status(ctx)
	if err != nil {
		return "", err
	}
	bs, err := json.Marshal(st)
	if err != nil {
		return "", err
	}
	return string(bs), nil
}

// Login starts an interactive login and returns the auth URL to open.
// An empty URL means the node is already logged in.
func (b *Bridge) Login() (string, error) {
	if err := b.Start(); err != nil {
		return "", err
	}
	b.mu.Lock()
	lc := b.lc
	b.mu.Unlock()

	ctx, cancel := context.WithTimeout(b.ctx, statusTimeout)
	st, err := lc.Status(ctx)
	cancel()
	if err == nil && st != nil && st.BackendState == "Running" {
		return "", nil
	}
	if err == nil && st != nil && st.AuthURL != "" {
		return st.AuthURL, nil
	}

	ctx, cancel = context.WithTimeout(b.ctx, statusTimeout)
	err = lc.StartLoginInteractive(ctx)
	cancel()
	if err != nil {
		b.addLog("login-interactive failed: %v", err)
	}

	deadline := time.Now().Add(loginWaitLimit)
	for time.Now().Before(deadline) {
		ctx, cancel = context.WithTimeout(b.ctx, statusTimeout)
		st, err = lc.Status(ctx)
		cancel()
		if err == nil && st != nil {
			if st.AuthURL != "" {
				b.addLog("auth url ready")
				return st.AuthURL, nil
			}
			if st.BackendState == "Running" {
				return "", nil
			}
		}
		select {
		case <-b.ctx.Done():
			return "", b.ctx.Err()
		case <-time.After(400 * time.Millisecond):
		}
	}
	if err != nil {
		return "", err
	}
	return "", nil
}

// Logout forgets the current node identity (keeps the local state dir).
func (b *Bridge) Logout() error {
	b.mu.Lock()
	lc := b.lc
	b.mu.Unlock()
	if lc == nil {
		return nil
	}
	ctx, cancel := context.WithTimeout(b.ctx, statusTimeout)
	defer cancel()
	if err := lc.Logout(ctx); err != nil {
		return err
	}
	b.addLog("logged out")
	return nil
}

// SetExitNode selects an exit node by stable node ID. Empty clears it.
func (b *Bridge) SetExitNode(stableID string) error {
	if err := b.Start(); err != nil {
		return err
	}
	b.mu.Lock()
	lc := b.lc
	b.mu.Unlock()
	ctx, cancel := context.WithTimeout(b.ctx, statusTimeout)
	defer cancel()
	mp := &ipn.MaskedPrefs{
		ExitNodeIDSet: true,
		ExitNodeIPSet: true,
		Prefs: ipn.Prefs{
			ExitNodeID: tailcfg.StableNodeID(strings.TrimSpace(stableID)),
		},
	}
	_, err := lc.EditPrefs(ctx, mp)
	if err != nil {
		b.addLog("set exit node failed: %v", err)
		return err
	}
	b.addLog("exit node set to %q", stableID)
	return nil
}

// SetRouteAll controls accepting subnet routes advertised by peers.
func (b *Bridge) SetRouteAll(enabled bool) error {
	if err := b.Start(); err != nil {
		return err
	}
	b.mu.Lock()
	lc := b.lc
	b.mu.Unlock()
	ctx, cancel := context.WithTimeout(b.ctx, statusTimeout)
	defer cancel()
	_, err := lc.EditPrefs(ctx, &ipn.MaskedPrefs{
		RouteAllSet: true,
		Prefs:       ipn.Prefs{RouteAll: enabled},
	})
	if err != nil {
		b.addLog("set route-all failed: %v", err)
		return err
	}
	return nil
}

// SetHostname renames the node in the tailnet.
func (b *Bridge) SetHostname(hostname string) error {
	if err := b.Start(); err != nil {
		return err
	}
	b.mu.Lock()
	lc := b.lc
	b.mu.Unlock()
	name := sanitizeHostname(hostname)
	ctx, cancel := context.WithTimeout(b.ctx, statusTimeout)
	defer cancel()
	_, err := lc.EditPrefs(ctx, &ipn.MaskedPrefs{
		HostnameSet: true,
		Prefs:       ipn.Prefs{Hostname: name},
	})
	if err != nil {
		return err
	}
	b.mu.Lock()
	b.hostname = name
	b.mu.Unlock()
	return nil
}

// StartSocks starts the loopback SOCKS5 listener and returns the bound port.
// Pass 0 to pick a free port.
func (b *Bridge) StartSocks(port int) (int, error) {
	if err := b.Start(); err != nil {
		return 0, err
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.socksLn != nil {
		return b.socksPort, nil
	}
	ln, err := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", port))
	if err != nil {
		return 0, err
	}
	b.socksLn = ln
	b.socksPort = ln.Addr().(*net.TCPAddr).Port
	b.addLog("socks5 listening on 127.0.0.1:%d", b.socksPort)
	go b.acceptSocks(ln)
	return b.socksPort, nil
}

// SocksPort returns the current SOCKS5 port, or 0 when stopped.
func (b *Bridge) SocksPort() int {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.socksPort
}

// StopSocks closes the SOCKS5 listener.
func (b *Bridge) StopSocks() {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.stopSocksLocked()
}

func (b *Bridge) stopSocksLocked() {
	if b.socksLn != nil {
		_ = b.socksLn.Close()
		b.socksLn = nil
		b.socksPort = 0
	}
}

// StartDNS starts a loopback DNS server (UDP+TCP) that answers using the
// tailnet's DNS configuration (MagicDNS, split DNS, upstream resolvers).
func (b *Bridge) StartDNS(port int) (int, error) {
	if err := b.Start(); err != nil {
		return 0, err
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.dnsUDP != nil {
		return b.dnsPort, nil
	}
	pc, err := net.ListenPacket("udp", fmt.Sprintf("127.0.0.1:%d", port))
	if err != nil {
		return 0, err
	}
	actual := pc.LocalAddr().(*net.UDPAddr).Port
	ln, err := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", actual))
	if err != nil {
		_ = pc.Close()
		return 0, err
	}
	b.dnsUDP = pc
	b.dnsTCP = ln
	b.dnsPort = actual
	b.addLog("dns listening on 127.0.0.1:%d (udp+tcp)", actual)
	go b.serveDNSUDP(pc)
	go b.serveDNSTCP(ln)
	return actual, nil
}

// DNSPort returns the current DNS port, or 0 when stopped.
func (b *Bridge) DNSPort() int {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.dnsPort
}

// StopDNS closes the DNS listeners.
func (b *Bridge) StopDNS() {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.stopDNSLocked()
}

func (b *Bridge) stopDNSLocked() {
	if b.dnsUDP != nil {
		_ = b.dnsUDP.Close()
		b.dnsUDP = nil
	}
	if b.dnsTCP != nil {
		_ = b.dnsTCP.Close()
		b.dnsTCP = nil
	}
	b.dnsPort = 0
}

// LookupIP resolves a MagicDNS name through the tailnet and returns a
// comma-separated list of addresses.
func (b *Bridge) LookupIP(name string) (string, error) {
	if err := b.Start(); err != nil {
		return "", err
	}
	b.mu.Lock()
	srv := b.srv
	b.mu.Unlock()
	ctx, cancel := context.WithTimeout(b.ctx, 10*time.Second)
	defer cancel()
	ips, err := srv.LookupIP(ctx, "ip", name)
	if err != nil {
		return "", err
	}
	out := make([]string, 0, len(ips))
	for _, ip := range ips {
		out = append(out, ip.String())
	}
	return strings.Join(out, ","), nil
}

// Ping peers a tailnet node (host may be an IP or MagicDNS name) and
// returns a short human-readable result.
func (b *Bridge) Ping(host string) (string, error) {
	if err := b.Start(); err != nil {
		return "", err
	}
	b.mu.Lock()
	srv, lc := b.srv, b.lc
	b.mu.Unlock()
	ctx, cancel := context.WithTimeout(b.ctx, 15*time.Second)
	defer cancel()

	var ip netip.Addr
	if a, err := netip.ParseAddr(host); err == nil {
		ip = a
	} else {
		ips, err := srv.LookupIP(ctx, "ip4", host)
		if err != nil || len(ips) == 0 {
			return "", fmt.Errorf("resolve %s: %w", host, err)
		}
		ip = ips[0]
	}
	res, err := lc.Ping(ctx, ip, tailcfg.PingDisco)
	if err != nil {
		return "", err
	}
	if res.Err != "" {
		return "", errors.New(res.Err)
	}
	return fmt.Sprintf("%s: %dms", ip, int64(res.LatencySeconds*1000)), nil
}

// Version returns the embedded tailscale client version.
func (b *Bridge) Version() string {
	return "tailscale-tsnet/" + version.Short()
}

// ---------------------------------------------------------------------------
// DNS server

func (b *Bridge) answerDNS(query []byte) []byte {
	var q dnsmessage.Message
	if err := q.Unpack(query); err != nil {
		return nil
	}
	if len(q.Questions) == 0 {
		return nil
	}
	question := q.Questions[0]

	b.mu.Lock()
	lc, srv := b.lc, b.srv
	b.mu.Unlock()
	if srv == nil {
		return servFail(q)
	}
	ctx, cancel := context.WithTimeout(b.ctx, 10*time.Second)
	defer cancel()

	// LookupIP goes straight through the backend's DNS manager and is the
	// reliable path on Android. localapi QueryDNS can return an empty body in
	// the app process, so use it only for record types LookupIP cannot model.
	if question.Type == dnsmessage.TypeA || question.Type == dnsmessage.TypeAAAA {
		network := "ip4"
		if question.Type == dnsmessage.TypeAAAA {
			network = "ip6"
		}
		name := strings.TrimSuffix(question.Name.String(), ".")
		ips, err := srv.LookupIP(ctx, network, name)
		if err == nil && len(ips) > 0 {
			return packAddressAnswer(q, question, ips)
		}
		if err != nil {
			b.addLog("dns lookup %s %s: %v", question.Name, question.Type, err)
		}
	}

	if lc == nil {
		return servFail(q)
	}
	resp, _, err := lc.QueryDNS(ctx, question.Name.String(), question.Type.String())
	if err != nil || len(resp) == 0 {
		b.addLog("dns %s %s failed: err=%v len=%d", question.Name, question.Type, err, len(resp))
		return servFail(q)
	}
	return resp
}

func packAddressAnswer(q dnsmessage.Message, question dnsmessage.Question, ips []netip.Addr) []byte {
	resp := dnsmessage.Message{
		Header: dnsmessage.Header{
			ID:                 q.Header.ID,
			Response:           true,
			OpCode:             q.Header.OpCode,
			RecursionDesired:   q.Header.RecursionDesired,
			RecursionAvailable: true,
		},
		Questions: q.Questions,
	}
	for _, ip := range ips {
		hdr := dnsmessage.ResourceHeader{
			Name:  question.Name,
			Class: dnsmessage.ClassINET,
			TTL:   5,
		}
		if question.Type == dnsmessage.TypeA && ip.Is4() {
			hdr.Type = dnsmessage.TypeA
			resp.Answers = append(resp.Answers, dnsmessage.Resource{
				Header: hdr,
				Body:   &dnsmessage.AResource{A: ip.As4()},
			})
		} else if question.Type == dnsmessage.TypeAAAA && ip.Is6() {
			hdr.Type = dnsmessage.TypeAAAA
			resp.Answers = append(resp.Answers, dnsmessage.Resource{
				Header: hdr,
				Body:   &dnsmessage.AAAAResource{AAAA: ip.As16()},
			})
		}
	}
	if len(resp.Answers) == 0 {
		return servFail(q)
	}
	out, err := resp.Pack()
	if err != nil {
		return servFail(q)
	}
	return out
}

func servFail(q dnsmessage.Message) []byte {
	q.Header.Response = true
	q.Header.RCode = dnsmessage.RCodeServerFailure
	q.Questions = nil
	q.Answers = nil
	out, err := q.Pack()
	if err != nil {
		return nil
	}
	return out
}

func (b *Bridge) serveDNSUDP(pc net.PacketConn) {
	buf := make([]byte, 4096)
	for {
		n, addr, err := pc.ReadFrom(buf)
		if err != nil {
			return
		}
		query := append([]byte(nil), buf[:n]...)
		go func() {
			if resp := b.answerDNS(query); len(resp) > 0 {
				_, _ = pc.WriteTo(resp, addr)
			}
		}()
	}
}

func (b *Bridge) serveDNSTCP(ln net.Listener) {
	for {
		conn, err := ln.Accept()
		if err != nil {
			return
		}
		go func(c net.Conn) {
			defer c.Close()
			_ = c.SetDeadline(time.Now().Add(15 * time.Second))
			for {
				var lenBuf [2]byte
				if _, err := io.ReadFull(c, lenBuf[:]); err != nil {
					return
				}
				l := int(binary.BigEndian.Uint16(lenBuf[:]))
				if l <= 0 || l > 65535 {
					return
				}
				query := make([]byte, l)
				if _, err := io.ReadFull(c, query); err != nil {
					return
				}
				resp := b.answerDNS(query)
				if len(resp) == 0 {
					return
				}
				out := make([]byte, 2+len(resp))
				binary.BigEndian.PutUint16(out[:2], uint16(len(resp)))
				copy(out[2:], resp)
				if _, err := c.Write(out); err != nil {
					return
				}
			}
		}(conn)
	}
}

// ---------------------------------------------------------------------------
// SOCKS5 server

func (b *Bridge) acceptSocks(ln net.Listener) {
	for {
		conn, err := ln.Accept()
		if err != nil {
			return
		}
		go b.handleSocks(conn)
	}
}

func (b *Bridge) handleSocks(conn net.Conn) {
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(30 * time.Second))

	br := newBufferedReader(conn)
	// Version + method negotiation.
	head := make([]byte, 2)
	if _, err := io.ReadFull(br, head); err != nil || head[0] != 5 {
		return
	}
	methods := make([]byte, int(head[1]))
	if _, err := io.ReadFull(br, methods); err != nil {
		return
	}
	if _, err := conn.Write([]byte{5, 0}); err != nil { // no auth
		return
	}

	req := make([]byte, 4)
	if _, err := io.ReadFull(br, req); err != nil {
		return
	}
	if req[0] != 5 {
		return
	}
	cmd := req[1]
	host, port, err := readSocksAddr(br, req[3])
	if err != nil {
		writeSocksReply(conn, 0x08, nil)
		return
	}
	_ = conn.SetDeadline(time.Time{})

	switch cmd {
	case 0x01: // CONNECT
		dst := net.JoinHostPort(host, fmt.Sprint(port))
		ctx, cancel := context.WithTimeout(b.ctx, dialTimeout)
		defer cancel()
		b.mu.Lock()
		srv := b.srv
		b.mu.Unlock()
		if srv == nil {
			writeSocksReply(conn, 0x01, nil)
			return
		}
		up, err := srv.Dial(ctx, "tcp", dst)
		if err != nil {
			b.addLog("socks connect %s: %v", dst, err)
			writeSocksReply(conn, 0x05, nil)
			return
		}
		defer up.Close()
		if err := writeSocksReply(conn, 0x00, up.LocalAddr()); err != nil {
			return
		}
		pipe(conn, up)
	case 0x03: // UDP ASSOCIATE
		b.handleSocksUDP(conn, br)
	default:
		writeSocksReply(conn, 0x07, nil)
	}
}

func (b *Bridge) handleSocksUDP(conn net.Conn, br io.Reader) {
	udp, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		writeSocksReply(conn, 0x01, nil)
		return
	}
	defer udp.Close()
	if err := writeSocksReply(conn, 0x00, udp.LocalAddr()); err != nil {
		return
	}

	type session struct {
		conn net.Conn
	}
	var mu sync.Mutex
	sessions := map[string]*session{}
	defer func() {
		mu.Lock()
		for _, s := range sessions {
			_ = s.conn.Close()
		}
		sessions = nil
		mu.Unlock()
	}()

	// Watch the control connection; when it closes, the association ends.
	go func() {
		_, _ = io.Copy(io.Discard, br)
		_ = udp.Close()
	}()

	buf := make([]byte, 65535)
	for {
		n, addr, err := udp.ReadFromUDP(buf)
		if err != nil {
			return
		}
		host, port, payload, err := parseSocksUDPRequest(buf[:n])
		if err != nil {
			continue
		}
		dst := net.JoinHostPort(host, fmt.Sprint(port))

		mu.Lock()
		s := sessions[dst]
		if s == nil {
			ctx, cancel := context.WithTimeout(b.ctx, dialTimeout)
			b.mu.Lock()
			srv := b.srv
			b.mu.Unlock()
			if srv == nil {
				cancel()
				mu.Unlock()
				continue
			}
			c, derr := srv.Dial(ctx, "udp", dst)
			cancel()
			if derr != nil {
				mu.Unlock()
				continue
			}
			s = &session{conn: c}
			sessions[dst] = s
			go func(dst string, s *session) {
				rbuf := make([]byte, 65535)
				for {
					_ = s.conn.SetReadDeadline(time.Now().Add(5 * time.Minute))
					rn, rerr := s.conn.Read(rbuf)
					if rerr != nil {
						mu.Lock()
						if sessions[dst] == s {
							delete(sessions, dst)
						}
						mu.Unlock()
						_ = s.conn.Close()
						return
					}
					resp := buildSocksUDPResponse(s.conn.RemoteAddr(), rbuf[:rn])
					_, _ = udp.WriteToUDP(resp, addr)
				}
			}(dst, s)
		}
		mu.Unlock()
		_ = s.conn.SetWriteDeadline(time.Now().Add(10 * time.Second))
		if _, werr := s.conn.Write(payload); werr != nil {
			mu.Lock()
			if sessions[dst] == s {
				delete(sessions, dst)
			}
			mu.Unlock()
			_ = s.conn.Close()
		}
	}
}

func parseSocksUDPRequest(pkt []byte) (host string, port uint16, payload []byte, err error) {
	if len(pkt) < 10 || pkt[0] != 0 || pkt[1] != 0 {
		return "", 0, nil, errors.New("bad udp header")
	}
	if pkt[2] != 0 {
		return "", 0, nil, errors.New("fragmented udp unsupported")
	}
	atyp := pkt[3]
	off := 4
	switch atyp {
	case 1:
		if len(pkt) < off+4+2 {
			return "", 0, nil, errors.New("short ipv4")
		}
		host = net.IP(pkt[off : off+4]).String()
		off += 4
	case 4:
		if len(pkt) < off+16+2 {
			return "", 0, nil, errors.New("short ipv6")
		}
		host = net.IP(pkt[off : off+16]).String()
		off += 16
	case 3:
		if len(pkt) < off+1 {
			return "", 0, nil, errors.New("short domain")
		}
		l := int(pkt[off])
		off++
		if len(pkt) < off+l+2 {
			return "", 0, nil, errors.New("short domain")
		}
		host = string(pkt[off : off+l])
		off += l
	default:
		return "", 0, nil, errors.New("bad atyp")
	}
	port = binary.BigEndian.Uint16(pkt[off : off+2])
	off += 2
	return host, port, pkt[off:], nil
}

func buildSocksUDPResponse(addr net.Addr, payload []byte) []byte {
	var host net.IP
	var port int
	switch a := addr.(type) {
	case *net.UDPAddr:
		host, port = a.IP, a.Port
	default:
		h, p, err := net.SplitHostPort(addr.String())
		if err != nil {
			return nil
		}
		host = net.ParseIP(h)
		fmt.Sscanf(p, "%d", &port)
	}
	if host == nil || host.IsUnspecified() {
		host = net.IPv4zero
	}
	if ip4 := host.To4(); ip4 != nil {
		out := make([]byte, 4+4+2+len(payload))
		out[3] = 1
		copy(out[4:8], ip4)
		binary.BigEndian.PutUint16(out[8:10], uint16(port))
		copy(out[10:], payload)
		return out
	}
	out := make([]byte, 4+16+2+len(payload))
	out[3] = 4
	copy(out[4:20], host.To16())
	binary.BigEndian.PutUint16(out[20:22], uint16(port))
	copy(out[22:], payload)
	return out
}

func readSocksAddr(r io.Reader, atyp byte) (string, uint16, error) {
	switch atyp {
	case 1:
		b := make([]byte, 4)
		if _, err := io.ReadFull(r, b); err != nil {
			return "", 0, err
		}
		port, err := readPort(r)
		return net.IP(b).String(), port, err
	case 4:
		b := make([]byte, 16)
		if _, err := io.ReadFull(r, b); err != nil {
			return "", 0, err
		}
		port, err := readPort(r)
		return net.IP(b).String(), port, err
	case 3:
		var l [1]byte
		if _, err := io.ReadFull(r, l[:]); err != nil {
			return "", 0, err
		}
		b := make([]byte, int(l[0]))
		if _, err := io.ReadFull(r, b); err != nil {
			return "", 0, err
		}
		port, err := readPort(r)
		return string(b), port, err
	default:
		return "", 0, errors.New("bad address type")
	}
}

func readPort(r io.Reader) (uint16, error) {
	var b [2]byte
	if _, err := io.ReadFull(r, b[:]); err != nil {
		return 0, err
	}
	return binary.BigEndian.Uint16(b[:]), nil
}

func writeSocksReply(w io.Writer, rep byte, addr net.Addr) error {
	out := []byte{5, rep, 0, 1, 0, 0, 0, 0, 0, 0}
	if addr != nil {
		if host, portStr, err := net.SplitHostPort(addr.String()); err == nil {
			var port int
			fmt.Sscanf(portStr, "%d", &port)
			if ip := net.ParseIP(host); ip != nil {
				if ip4 := ip.To4(); ip4 != nil {
					out = []byte{5, rep, 0, 1, ip4[0], ip4[1], ip4[2], ip4[3], 0, 0}
					binary.BigEndian.PutUint16(out[8:], uint16(port))
				} else if ip16 := ip.To16(); ip16 != nil {
					out = make([]byte, 22)
					out[0], out[1], out[3] = 5, rep, 4
					copy(out[4:], ip16)
					binary.BigEndian.PutUint16(out[20:], uint16(port))
				}
			}
		}
	}
	_, err := w.Write(out)
	return err
}

func pipe(a, b net.Conn) {
	done := make(chan struct{}, 2)
	cp := func(dst, src net.Conn) {
		_, _ = io.Copy(dst, src)
		if c, ok := dst.(interface{ CloseWrite() error }); ok {
			_ = c.CloseWrite()
		}
		done <- struct{}{}
	}
	go cp(a, b)
	go cp(b, a)
	<-done
}

// small buffered reader that can be handed to io.Copy after the handshake
type bufferedReader struct {
	r io.Reader
	b []byte
}

func newBufferedReader(r io.Reader) *bufferedReader {
	return &bufferedReader{r: r}
}

func (b *bufferedReader) Read(p []byte) (int, error) {
	if len(b.b) > 0 {
		n := copy(p, b.b)
		b.b = b.b[n:]
		return n, nil
	}
	return b.r.Read(p)
}

// Compile-time check that ipnstate is part of the AAR surface.
var _ = (*ipnstate.Status)(nil)
