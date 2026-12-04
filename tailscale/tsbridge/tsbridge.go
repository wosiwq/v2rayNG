// Package tsbridge embeds a userspace Tailscale node (tsnet) into v2rayNG.
// It exposes gomobile-friendly lifecycle controls, an authenticated SOCKS5
// server, a loopback DNS server, and WatchIPNBus-driven state callbacks.
package tsbridge

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"syscall"
	"time"

	"tailscale.com/client/local"
	"tailscale.com/ipn"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/ipn/store"
	"tailscale.com/net/socks5"
	"tailscale.com/net/tsaddr"
	"tailscale.com/tailcfg"
	"tailscale.com/tsnet"
	"tailscale.com/version"
)

const (
	dialTimeout    = 20 * time.Second
	opTimeout      = 10 * time.Second
	pingTimeout    = 15 * time.Second
	maxLogLines    = 2000
	portInUseTag   = "port_in_use:"
	watchRetryWait = 1500 * time.Millisecond
)

var (
	errNotStarted          = errors.New("tailscale bridge is not started")
	errExitNodeUnavailable = errors.New("exit node is selected but unavailable")
)

var ioReadFull = io.ReadFull

// Config holds the startup parameters for Bridge.
type Config struct {
	DataDir      string
	Hostname     string
	ControlURL   string
	AuthKey      string
	SocksPort    int
	SocksUser    string
	SocksPass    string
	DNSPort      int
	AcceptRoutes bool
	ExitNodeID   string
}

// NewConfig returns a Config with safe defaults.
func NewConfig() *Config {
	return &Config{
		AcceptRoutes: true,
	}
}

// StateCallback receives JSON state updates pushed from WatchIPNBus.
type StateCallback interface {
	OnState(stateJSON string)
}

// BridgeState is the JSON snapshot pushed to Kotlin via StateCallback.
type BridgeState struct {
	BackendState   string       `json:"backendState"`
	AuthURL        string       `json:"authUrl"`
	ErrMessage     string       `json:"errMessage"`
	LoginFinished  bool         `json:"loginFinished"`
	Hostname       string       `json:"hostname"`
	Account        string       `json:"account"`
	Tailnet        string       `json:"tailnet"`
	SelfIPv4       string       `json:"selfIpv4"`
	SelfIPv6       string       `json:"selfIpv6"`
	MagicDNSSuffix string       `json:"magicDnsSuffix"`
	ExitNodeID     string       `json:"exitNodeId"`
	ExitNodeOnline bool         `json:"exitNodeOnline"`
	Health         []string     `json:"health"`
	SubnetRoutes   []string     `json:"subnetRoutes"`
	Version        string       `json:"version"`
	Peers          []BridgePeer `json:"peers"`
}

// BridgePeer describes a single peer in BridgeState.
type BridgePeer struct {
	ID              string   `json:"id"`
	Name            string   `json:"name"`
	DNSName         string   `json:"dnsName"`
	OS              string   `json:"os"`
	IPv4            string   `json:"ipv4"`
	IPv6            string   `json:"ipv6"`
	Online          bool     `json:"online"`
	LastSeenMs      int64    `json:"lastSeenMs"`
	ExitNodeCapable bool     `json:"exitNodeCapable"`
	SubnetRoutes    []string `json:"subnetRoutes"`
	Connection      string   `json:"connection"`
	ClientVersion   string   `json:"clientVersion"`
}

type ringLog struct {
	mu    sync.Mutex
	buf   []string
	next  int
	count int
}

func newRingLog(capacity int) *ringLog {
	if capacity <= 0 {
		capacity = maxLogLines
	}
	return &ringLog{buf: make([]string, capacity)}
}

func (r *ringLog) append(line string) {
	r.mu.Lock()
	r.buf[r.next] = line
	r.next = (r.next + 1) % len(r.buf)
	if r.count < len(r.buf) {
		r.count++
	}
	r.mu.Unlock()
}

func (r *ringLog) snapshot() string {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.count == 0 {
		return ""
	}
	out := make([]string, r.count)
	start := (r.next - r.count + len(r.buf)) % len(r.buf)
	for i := 0; i < r.count; i++ {
		out[i] = r.buf[(start+i)%len(r.buf)]
	}
	return strings.Join(out, "\n")
}

func (r *ringLog) clear() {
	r.mu.Lock()
	clear(r.buf)
	r.next = 0
	r.count = 0
	r.mu.Unlock()
}

type exitNodePolicy struct {
	exitNodeID      string
	exitNodeOnline  bool
	acceptRoutes    bool
	acceptedSubnets []netip.Prefix
	magicDNSSuffix  string
	tailnetHosts    map[string]struct{}
}

// isAllowedIPWithoutExitNode reports whether addr is reachable inside the
// tailnet (100.64.0.0/10, fd7a:115c:a1e0::/48) or an accepted non-default
// subnet route, so traffic is allowed even while the selected exit node is down.
func isAllowedIPWithoutExitNode(policy exitNodePolicy, addr netip.Addr) bool {
	if !addr.IsValid() {
		return false
	}
	ip := addr.Unmap()
	if tsaddr.IsTailscaleIP(ip) {
		return true
	}
	if !policy.acceptRoutes {
		return false
	}
	for _, pfx := range policy.acceptedSubnets {
		if pfx.Bits() == 0 {
			continue
		}
		if pfx.Contains(ip) {
			return true
		}
	}
	return false
}

// isTailnetHostname reports whether host belongs to MagicDNS or a known
// tailnet peer name.
func isTailnetHostname(policy exitNodePolicy, host string) bool {
	h := strings.ToLower(strings.TrimSuffix(strings.TrimSpace(host), "."))
	if h == "" {
		return false
	}
	if h == "ts.net" || strings.HasSuffix(h, ".ts.net") {
		return true
	}
	if policy.magicDNSSuffix != "" {
		sfx := strings.ToLower(strings.TrimSuffix(policy.magicDNSSuffix, "."))
		if h == sfx || strings.HasSuffix(h, "."+sfx) {
			return true
		}
	}
	if _, ok := policy.tailnetHosts[h]; ok {
		return true
	}
	return false
}

// checkExitNodeDial enforces the fail-closed rule when an exit node is selected
// but unavailable. It returns nil if dialing host may proceed directly,
// errExitNodeUnavailable if it must be rejected immediately, or needResolve=true
// when host is a non-IP name that must be resolved and checked against allowed
// IPs before dialing.
func checkExitNodeDial(policy exitNodePolicy, host string) (needResolve bool, err error) {
	if policy.exitNodeID == "" || policy.exitNodeOnline {
		return false, nil
	}
	clean := strings.TrimSuffix(strings.TrimSpace(host), ".")
	if addr, parseErr := netip.ParseAddr(clean); parseErr == nil {
		if isAllowedIPWithoutExitNode(policy, addr) {
			return false, nil
		}
		return false, errExitNodeUnavailable
	}
	if isTailnetHostname(policy, clean) {
		return true, nil
	}
	if policy.acceptRoutes && len(policy.acceptedSubnets) > 0 {
		return true, nil
	}
	return false, errExitNodeUnavailable
}

// Bridge is a gomobile-friendly wrapper around a tsnet.Server.
type Bridge struct {
	mu        sync.Mutex
	cfg       Config
	srv       *tsnet.Server
	lc        *local.Client
	ctx       context.Context
	cancel    context.CancelFunc
	starting  bool
	startDone chan struct{}
	watchEnd  chan struct{}

	socksLn   net.Listener
	socksPort int
	socksUser string
	socksPass string
	dnsUDP    net.PacketConn
	dnsTCP    net.Listener
	dnsPort   int

	cbMu sync.RWMutex
	cb   StateCallback

	policyMu sync.RWMutex
	policy   exitNodePolicy

	peerVerMu    sync.RWMutex
	peerVersions map[string]string

	logs *ringLog

	startServerFn func(*tsnet.Server) error
	closeServerFn func(*tsnet.Server) error
}

// NewBridge creates a stopped Bridge configured with cfg.
func NewBridge(cfg *Config) (*Bridge, error) {
	if cfg == nil {
		return nil, errors.New("config is required")
	}
	dataDir := strings.TrimSpace(cfg.DataDir)
	if dataDir == "" {
		return nil, errors.New("dataDir is required")
	}
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		return nil, fmt.Errorf("create state dir: %w", err)
	}
	c := *cfg
	c.DataDir = dataDir
	c.Hostname = sanitizeHostname(c.Hostname)
	c.ControlURL = strings.TrimSpace(c.ControlURL)
	c.AuthKey = strings.TrimSpace(c.AuthKey)
	c.ExitNodeID = strings.TrimSpace(c.ExitNodeID)

	return &Bridge{
		cfg: c,
		policy: exitNodePolicy{
			exitNodeID:   c.ExitNodeID,
			acceptRoutes: c.AcceptRoutes,
			tailnetHosts: map[string]struct{}{},
		},
		peerVersions: map[string]string{},
		logs:         newRingLog(maxLogLines),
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

func ensureEnvDirs(baseDir string) {
	setIfUnset := func(key, sub string) {
		if os.Getenv(key) != "" {
			return
		}
		target := baseDir
		if sub != "" {
			target = filepath.Join(baseDir, sub)
			_ = os.MkdirAll(target, 0o700)
		}
		_ = os.Setenv(key, target)
	}
	setIfUnset("HOME", "")
	setIfUnset("XDG_CONFIG_HOME", "config")
	setIfUnset("XDG_CACHE_HOME", "cache")
	setIfUnset("XDG_STATE_HOME", "state")
	setIfUnset("XDG_DATA_HOME", "data")
}

func wrapPortError(kind string, port int, err error) error {
	if errors.Is(err, syscall.EADDRINUSE) {
		return fmt.Errorf("%s %s 127.0.0.1:%d: %w", portInUseTag, kind, port, err)
	}
	return fmt.Errorf("listen %s 127.0.0.1:%d: %w", kind, port, err)
}

// SetStateCallback registers the callback that receives WatchIPNBus state JSON.
func (b *Bridge) SetStateCallback(cb StateCallback) {
	b.cbMu.Lock()
	b.cb = cb
	b.cbMu.Unlock()
}

func (b *Bridge) emitState(state BridgeState) {
	b.cbMu.RLock()
	cb := b.cb
	b.cbMu.RUnlock()
	if cb == nil {
		return
	}
	bs, err := json.Marshal(state)
	if err != nil {
		b.addLog("marshal state failed: %v", err)
		return
	}
	cb.OnState(string(bs))
}

func (b *Bridge) addLog(format string, args ...any) {
	line := fmt.Sprintf(format, args...)
	b.logs.append(time.Now().Format("15:04:05") + " " + line)
	if os.Getenv("TSBRIDGE_DEBUG") == "1" {
		log.Printf("tsbridge: %s", line)
	}
}

// Logs returns the fixed-capacity ring buffer logs.
func (b *Bridge) Logs() string {
	return b.logs.snapshot()
}

// ClearLogs drops the in-memory log buffer.
func (b *Bridge) ClearLogs() {
	b.logs.clear()
}

// Version returns the embedded tailscale.com version string.
func (b *Bridge) Version() string {
	return version.Short()
}

func (b *Bridge) startServer(s *tsnet.Server) error {
	if b.startServerFn != nil {
		return b.startServerFn(s)
	}
	return s.Start()
}

func (b *Bridge) closeServer(s *tsnet.Server) error {
	if b.closeServerFn != nil {
		return b.closeServerFn(s)
	}
	return s.Close()
}

// Start brings up tsnet, applies configured prefs, binds SOCKS5 and DNS on the
// configured ports, and starts the WatchIPNBus event loop.
func (b *Bridge) Start() error {
	b.mu.Lock()
	if b.srv != nil {
		b.mu.Unlock()
		return nil
	}
	if b.starting {
		b.mu.Unlock()
		return errors.New("tailscale bridge start already in progress")
	}
	ctx, cancel := context.WithCancel(context.Background())
	startDone := make(chan struct{})
	b.starting = true
	b.ctx = ctx
	b.cancel = cancel
	b.startDone = startDone
	cfg := b.cfg
	b.mu.Unlock()

	var started bool
	defer func() {
		if !started {
			cancel()
		}
		b.mu.Lock()
		if !started && b.ctx == ctx {
			b.ctx = nil
			b.cancel = nil
		}
		if b.startDone == startDone {
			b.starting = false
			b.startDone = nil
		}
		b.mu.Unlock()
		close(startDone)
	}()

	ensureEnvDirs(cfg.DataDir)
	if err := ctx.Err(); err != nil {
		return err
	}

	var st ipn.StateStore
	if s, err := store.NewFileStore(b.addLog, filepath.Join(cfg.DataDir, "tailscaled.state")); err == nil {
		st = s
	} else {
		b.addLog("state store fallback: %v", err)
	}

	s := &tsnet.Server{
		Dir:        cfg.DataDir,
		Store:      st,
		Hostname:   cfg.Hostname,
		AuthKey:    cfg.AuthKey,
		ControlURL: cfg.ControlURL,
		Logf:       b.addLog,
		UserLogf:   b.addLog,
	}

	// Run s.Start in a goroutine so Stop() can cancel via ctx without holding b.mu,
	// while still ensuring s.Close never runs concurrently with s.Start.
	startErrCh := make(chan error, 1)
	go func() {
		startErrCh <- b.startServer(s)
	}()

	select {
	case err := <-startErrCh:
		if err != nil {
			_ = b.closeServer(s)
			b.addLog("tsnet start failed: %v", err)
			return err
		}
	case <-ctx.Done():
		go func() {
			<-startErrCh
			_ = b.closeServer(s)
		}()
		b.addLog("tsnet start cancelled")
		return ctx.Err()
	}

	if err := ctx.Err(); err != nil {
		_ = b.closeServer(s)
		return err
	}

	lc, err := s.LocalClient()
	if err != nil {
		_ = b.closeServer(s)
		b.addLog("local client failed: %v", err)
		return err
	}

	b.updatePolicyConfig(cfg.ExitNodeID, cfg.AcceptRoutes)

	if err := b.applyInitialPrefs(ctx, lc, cfg); err != nil {
		if ctx.Err() != nil {
			_ = b.closeServer(s)
			return ctx.Err()
		}
		b.addLog("initial prefs warning: %v", err)
	}

	b.mu.Lock()
	if ctx.Err() != nil || b.ctx != ctx {
		b.mu.Unlock()
		_ = b.closeServer(s)
		if err := ctx.Err(); err != nil {
			return err
		}
		return context.Canceled
	}

	b.srv = s
	b.lc = lc
	b.socksUser = cfg.SocksUser
	b.socksPass = cfg.SocksPass

	if _, err := b.startSocksLocked(cfg.SocksPort, cfg.SocksUser, cfg.SocksPass); err != nil {
		b.stopSocksLocked()
		b.stopDNSLocked()
		b.srv = nil
		b.lc = nil
		b.mu.Unlock()
		_ = b.closeServer(s)
		return err
	}
	if _, err := b.startDNSLocked(cfg.DNSPort); err != nil {
		b.stopSocksLocked()
		b.stopDNSLocked()
		b.srv = nil
		b.lc = nil
		b.mu.Unlock()
		_ = b.closeServer(s)
		return err
	}

	watchEnd := make(chan struct{})
	b.watchEnd = watchEnd
	socksPort := b.socksPort
	dnsPort := b.dnsPort
	started = true
	b.mu.Unlock()

	go b.watchIPNBus(ctx, lc, watchEnd)

	b.addLog("tsnet started (hostname=%s socks=%d dns=%d)", cfg.Hostname, socksPort, dnsPort)
	return nil
}

func (b *Bridge) applyInitialPrefs(ctx context.Context, lc *local.Client, cfg Config) error {
	opCtx, cancel := context.WithTimeout(ctx, opTimeout)
	defer cancel()
	mp := &ipn.MaskedPrefs{
		RouteAllSet:   true,
		ExitNodeIDSet: true,
		ExitNodeIPSet: true,
		Prefs: ipn.Prefs{
			RouteAll:   cfg.AcceptRoutes,
			ExitNodeID: tailcfg.StableNodeID(cfg.ExitNodeID),
		},
	}
	_, err := lc.EditPrefs(opCtx, mp)
	return err
}

// Stop cancels in-flight operations, closes listeners, and shuts down tsnet.
func (b *Bridge) Stop() error {
	b.mu.Lock()
	cancel := b.cancel
	b.cancel = nil
	b.ctx = nil
	startDone := b.startDone
	watchEnd := b.watchEnd
	b.watchEnd = nil
	b.stopSocksLocked()
	b.stopDNSLocked()
	srv := b.srv
	b.srv = nil
	b.lc = nil
	b.mu.Unlock()

	if cancel != nil {
		cancel()
	}

	if startDone != nil {
		select {
		case <-startDone:
		case <-time.After(2 * time.Second):
		}
	}

	var closeErr error
	if srv != nil {
		closeErr = b.closeServer(srv)
		b.addLog("tsnet stopped")
	}

	if watchEnd != nil {
		select {
		case <-watchEnd:
		case <-time.After(2 * time.Second):
		}
	}
	return closeErr
}

// IsRunning reports whether the tsnet backend is started.
func (b *Bridge) IsRunning() bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.srv != nil
}

// SocksPort returns the bound SOCKS5 port, or 0 when stopped.
func (b *Bridge) SocksPort() int {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.socksPort
}

// DNSPort returns the bound DNS port, or 0 when stopped.
func (b *Bridge) DNSPort() int {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.dnsPort
}

// NotifyNetworkChanged refreshes the Android interface snapshot, updates the
// default route interface/gateway, and wakes netmon so tsnet re-probes links.
func (b *Bridge) NotifyNetworkChanged(interfacesJSON, defaultIface, defaultGateway string) {
	SetInterfacesJSON(interfacesJSON)
	SetDefaultRoute(defaultIface, defaultGateway)

	b.mu.Lock()
	srv := b.srv
	b.mu.Unlock()
	if srv == nil {
		return
	}
	if sys := srv.Sys(); sys != nil {
		if mon, ok := sys.NetMon.GetOK(); ok && mon != nil {
			mon.InjectEvent()
		}
	}
}

// StatusJSON returns the current aggregated BridgeState serialized as JSON.
func (b *Bridge) StatusJSON() (string, error) {
	b.mu.Lock()
	lc, ctxBase := b.lc, b.ctx
	b.mu.Unlock()
	if lc == nil || ctxBase == nil {
		st := BridgeState{
			BackendState: "Stopped",
			Version:      version.Short(),
		}
		bs, err := json.Marshal(st)
		return string(bs), err
	}
	ctx, cancel := context.WithTimeout(ctxBase, opTimeout)
	defer cancel()
	st, err := lc.Status(ctx)
	if err != nil {
		return "", err
	}
	snap := b.buildState(st, "", "", false)
	bs, err := json.Marshal(snap)
	if err != nil {
		return "", err
	}
	return string(bs), nil
}

// StartLoginInteractive initiates interactive browser login; the login URL is
// delivered asynchronously via StateCallback from WatchIPNBus.
func (b *Bridge) StartLoginInteractive() error {
	lc, ctxBase, err := b.requireClient()
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(ctxBase, opTimeout)
	defer cancel()
	if err := lc.StartLoginInteractive(ctx); err != nil {
		b.addLog("login-interactive failed: %v", err)
		return err
	}
	return nil
}

// LoginWithAuthKey authenticates an already-started node with a pre-auth key.
func (b *Bridge) LoginWithAuthKey(authKey string) error {
	key := strings.TrimSpace(authKey)
	if key == "" {
		return errors.New("auth key is empty")
	}
	lc, ctxBase, err := b.requireClient()
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(ctxBase, opTimeout)
	defer cancel()
	if err := lc.Start(ctx, ipn.Options{AuthKey: key}); err != nil {
		b.addLog("login-authkey failed: %v", err)
		return err
	}
	return nil
}

// Logout signs out of the current node identity without stopping listeners.
func (b *Bridge) Logout() error {
	b.mu.Lock()
	lc, ctxBase := b.lc, b.ctx
	b.mu.Unlock()
	if lc == nil || ctxBase == nil {
		return nil
	}
	ctx, cancel := context.WithTimeout(ctxBase, opTimeout)
	defer cancel()
	if err := lc.Logout(ctx); err != nil {
		return err
	}
	b.addLog("logged out")
	return nil
}

// SetExitNode selects an exit node by StableNodeID (empty clears it).
// Returns an error if the bridge is not started.
func (b *Bridge) SetExitNode(stableID string) error {
	lc, ctxBase, err := b.requireClient()
	if err != nil {
		return err
	}
	id := strings.TrimSpace(stableID)
	b.updatePolicyExitNode(id)

	ctx, cancel := context.WithTimeout(ctxBase, opTimeout)
	defer cancel()
	mp := &ipn.MaskedPrefs{
		ExitNodeIDSet: true,
		ExitNodeIPSet: true,
		Prefs: ipn.Prefs{
			ExitNodeID: tailcfg.StableNodeID(id),
		},
	}
	if _, err := lc.EditPrefs(ctx, mp); err != nil {
		b.addLog("set exit node failed: %v", err)
		return err
	}
	b.addLog("exit node set to %q", id)
	return nil
}

// SetAcceptRoutes toggles accepting peer-advertised subnet routes.
// Returns an error if the bridge is not started.
func (b *Bridge) SetAcceptRoutes(enabled bool) error {
	lc, ctxBase, err := b.requireClient()
	if err != nil {
		return err
	}
	b.updatePolicyAcceptRoutes(enabled)

	ctx, cancel := context.WithTimeout(ctxBase, opTimeout)
	defer cancel()
	if _, err := lc.EditPrefs(ctx, &ipn.MaskedPrefs{
		RouteAllSet: true,
		Prefs:       ipn.Prefs{RouteAll: enabled},
	}); err != nil {
		b.addLog("set accept-routes failed: %v", err)
		return err
	}
	return nil
}

// SetHostname updates the node hostname in the tailnet.
// Returns an error if the bridge is not started.
func (b *Bridge) SetHostname(hostname string) error {
	lc, ctxBase, err := b.requireClient()
	if err != nil {
		return err
	}
	name := sanitizeHostname(hostname)
	ctx, cancel := context.WithTimeout(ctxBase, opTimeout)
	defer cancel()
	if _, err := lc.EditPrefs(ctx, &ipn.MaskedPrefs{
		HostnameSet: true,
		Prefs:       ipn.Prefs{Hostname: name},
	}); err != nil {
		return err
	}
	b.mu.Lock()
	b.cfg.Hostname = name
	b.mu.Unlock()
	return nil
}

// RebindSocks rebinds the loopback SOCKS5 server to port with credentials.
// If binding the new port fails, the previous listener stays active.
func (b *Bridge) RebindSocks(port int, user, pass string) error {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.srv == nil {
		return errNotStarted
	}
	if b.socksLn != nil && b.socksPort == port && b.socksUser == user && b.socksPass == pass {
		return nil
	}
	oldLn := b.socksLn
	if oldLn != nil && b.socksPort == port {
		b.stopSocksLocked()
		oldLn = nil
	}
	ln, err := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", port))
	if err != nil {
		return wrapPortError("socks", port, err)
	}
	if oldLn != nil {
		_ = oldLn.Close()
	}
	b.serveSocksLocked(ln, user, pass)
	return nil
}

// RebindDNS rebinds the loopback DNS server (UDP+TCP) to port.
// If binding the new port fails, the previous listeners stay active.
func (b *Bridge) RebindDNS(port int) error {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.srv == nil {
		return errNotStarted
	}
	if b.dnsUDP != nil && b.dnsPort == port {
		return nil
	}
	oldUDP, oldTCP := b.dnsUDP, b.dnsTCP
	if oldUDP != nil && b.dnsPort == port {
		b.stopDNSLocked()
		oldUDP, oldTCP = nil, nil
	}
	pc, ln, actual, err := listenDNSAddrs(port)
	if err != nil {
		return err
	}
	if oldUDP != nil {
		_ = oldUDP.Close()
	}
	if oldTCP != nil {
		_ = oldTCP.Close()
	}
	b.dnsUDP = pc
	b.dnsTCP = ln
	b.dnsPort = actual
	b.addLog("dns listening on 127.0.0.1:%d (udp+tcp)", actual)
	go b.serveDNSUDP(pc)
	go b.serveDNSTCP(ln)
	return nil
}

// Ping sends a disco ping to a peer IP or MagicDNS name.
func (b *Bridge) Ping(host string) (string, error) {
	b.mu.Lock()
	srv, lc, ctxBase := b.srv, b.lc, b.ctx
	b.mu.Unlock()
	if srv == nil || lc == nil || ctxBase == nil {
		return "", errNotStarted
	}
	ctx, cancel := context.WithTimeout(ctxBase, pingTimeout)
	defer cancel()

	var ip netip.Addr
	if a, err := netip.ParseAddr(strings.TrimSpace(host)); err == nil {
		ip = a
	} else {
		ips, err := b.lookupIP(ctx, srv, lc, "ip4", host)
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
	via := ""
	switch {
	case res.Endpoint != "":
		via = "direct"
	case res.DERPRegionCode != "":
		via = "relay:" + res.DERPRegionCode
	}
	ms := int64(res.LatencySeconds * 1000)
	if via != "" {
		return fmt.Sprintf("%s (%s): %dms", ip, via, ms), nil
	}
	return fmt.Sprintf("%s: %dms", ip, ms), nil
}

func (b *Bridge) requireClient() (*local.Client, context.Context, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.lc == nil || b.ctx == nil {
		return nil, nil, errNotStarted
	}
	return b.lc, b.ctx, nil
}

// ---------------------------------------------------------------------------
// WatchIPNBus

func (b *Bridge) watchIPNBus(ctx context.Context, lc *local.Client, done chan struct{}) {
	defer close(done)

	mask := ipn.NotifyInitialState |
		ipn.NotifyInitialPrefs |
		ipn.NotifyInitialStatus |
		ipn.NotifyPeerChanges |
		ipn.NotifyPeerPatches |
		ipn.NotifyInitialHealthState |
		ipn.NotifyPeerWireGuardState

	for {
		if ctx.Err() != nil {
			return
		}
		watcher, err := lc.WatchIPNBus(ctx, mask)
		if err != nil {
			if ctx.Err() != nil {
				return
			}
			b.addLog("watch ipn bus failed: %v", err)
			select {
			case <-ctx.Done():
				return
			case <-time.After(watchRetryWait):
				continue
			}
		}

		b.consumeIPNBus(ctx, lc, watcher)
		_ = watcher.Close()

		if ctx.Err() != nil {
			return
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(watchRetryWait):
		}
	}
}

func (b *Bridge) consumeIPNBus(ctx context.Context, lc *local.Client, watcher *local.IPNBusWatcher) {
	var lastBrowseURL string
	for {
		n, err := watcher.Next()
		if err != nil {
			if ctx.Err() == nil {
				b.addLog("ipn bus ended: %v", err)
			}
			return
		}

		if len(n.PeersChanged) > 0 {
			b.recordPeerVersions(n.PeersChanged)
		}

		if n.BrowseToURL != nil {
			lastBrowseURL = *n.BrowseToURL
		}
		if n.State != nil && *n.State == ipn.Running {
			lastBrowseURL = ""
		}

		errMsg := ""
		if n.ErrMessage != nil {
			errMsg = *n.ErrMessage
		}
		loginFinished := n.LoginFinished != nil

		if n.InitialStatus != nil {
			snap := b.buildState(n.InitialStatus, lastBrowseURL, errMsg, loginFinished)
			b.emitState(snap)
			continue
		}

		shouldRefresh := n.State != nil ||
			n.BrowseToURL != nil ||
			n.ErrMessage != nil ||
			n.LoginFinished != nil ||
			n.Prefs != nil ||
			n.SelfChange != nil ||
			len(n.PeersChanged) > 0 ||
			len(n.PeerChangedPatch) > 0 ||
			len(n.PeersRemoved) > 0 ||
			len(n.PeerState) > 0 ||
			n.Health != nil

		if !shouldRefresh {
			continue
		}

		stCtx, cancel := context.WithTimeout(ctx, opTimeout)
		st, err := lc.Status(stCtx)
		cancel()
		if err != nil {
			if ctx.Err() != nil {
				return
			}
			b.addLog("status after bus notify failed: %v", err)
			continue
		}
		if st.BackendState == "Running" {
			lastBrowseURL = ""
		}
		snap := b.buildState(st, lastBrowseURL, errMsg, loginFinished)
		b.emitState(snap)
	}
}

// exitNodeState returns the selected exit node and whether it is usable now.
// ExitNodeStatus.Online is read from the netmap, which peer online patches do
// not update, so a node that went offline still reads online there; the peer's
// own status is current.
func exitNodeState(st *ipnstate.Status) (id string, online bool) {
	if st == nil || st.ExitNodeStatus == nil {
		return "", false
	}
	id = string(st.ExitNodeStatus.ID)
	online = st.ExitNodeStatus.Online
	for _, ps := range st.Peer {
		if ps != nil && string(ps.ID) == id {
			online = ps.Online
			break
		}
	}
	return id, st.BackendState == "Running" && online
}

func (b *Bridge) recordPeerVersions(nodes []*tailcfg.Node) {
	b.peerVerMu.Lock()
	defer b.peerVerMu.Unlock()
	for _, n := range nodes {
		if n == nil || n.StableID == "" || !n.Hostinfo.Valid() {
			continue
		}
		if v := shortClientVersion(n.Hostinfo.IPNVersion()); v != "" {
			b.peerVersions[string(n.StableID)] = v
		}
	}
}

func shortClientVersion(raw string) string {
	raw = strings.TrimSpace(raw)
	if raw == "" {
		return ""
	}
	if idx := strings.IndexByte(raw, '-'); idx > 0 {
		return raw[:idx]
	}
	return raw
}

func (b *Bridge) peerVersion(stableID string) string {
	b.peerVerMu.RLock()
	defer b.peerVerMu.RUnlock()
	return b.peerVersions[stableID]
}

func (b *Bridge) buildState(st *ipnstate.Status, browseURL, errMsg string, loginFinished bool) BridgeState {
	if st == nil {
		return BridgeState{
			BackendState: "Stopped",
			ErrMessage:   errMsg,
			Version:      version.Short(),
		}
	}

	authURL := strings.TrimSpace(browseURL)
	if authURL == "" {
		authURL = strings.TrimSpace(st.AuthURL)
	}
	if st.BackendState == "Running" {
		authURL = ""
	}

	var selfV4, selfV6 string
	for _, ip := range st.TailscaleIPs {
		u := ip.Unmap()
		if u.Is4() && selfV4 == "" {
			selfV4 = u.String()
		} else if u.Is6() && selfV6 == "" {
			selfV6 = u.String()
		}
	}

	suffix := ""
	tailnet := ""
	if st.CurrentTailnet != nil {
		suffix = strings.Trim(st.CurrentTailnet.MagicDNSSuffix, ".")
		tailnet = strings.TrimSpace(st.CurrentTailnet.Name)
	}
	if suffix == "" {
		suffix = strings.Trim(st.MagicDNSSuffix, ".")
	}

	hostname := ""
	account := ""
	tailnetHosts := map[string]struct{}{}
	if st.Self != nil {
		hostname = strings.TrimSpace(st.Self.HostName)
		if u, ok := st.User[st.Self.UserID]; ok {
			account = strings.TrimSpace(u.LoginName)
		}
		addHostName(tailnetHosts, st.Self.HostName, st.Self.DNSName)
	}

	peers := make([]BridgePeer, 0, len(st.Peer))
	subnetSet := map[string]struct{}{}
	var acceptedPrefixes []netip.Prefix

	for key, ps := range st.Peer {
		if ps == nil {
			continue
		}
		id := string(ps.ID)
		if id == "" {
			id = key.String()
		}
		var v4, v6 string
		for _, ip := range ps.TailscaleIPs {
			u := ip.Unmap()
			if u.Is4() && v4 == "" {
				v4 = u.String()
			} else if u.Is6() && v6 == "" {
				v6 = u.String()
			}
		}
		dnsName := strings.TrimSuffix(strings.TrimSpace(ps.DNSName), ".")
		addHostName(tailnetHosts, ps.HostName, dnsName)

		peerRoutes := extractPrimaryRoutes(ps)
		for _, pfx := range peerRoutes {
			s := pfx.String()
			subnetSet[s] = struct{}{}
			acceptedPrefixes = append(acceptedPrefixes, pfx)
		}
		peerRouteStrings := make([]string, 0, len(peerRoutes))
		for _, pfx := range peerRoutes {
			peerRouteStrings = append(peerRouteStrings, pfx.String())
		}

		var lastSeenMs int64
		if !ps.Online && !ps.LastSeen.IsZero() {
			lastSeenMs = ps.LastSeen.UnixMilli()
		}

		conn := ""
		switch {
		case strings.TrimSpace(ps.CurAddr) != "":
			conn = "direct"
		case strings.TrimSpace(ps.Relay) != "":
			conn = "relay:" + strings.TrimSpace(ps.Relay)
		}

		peers = append(peers, BridgePeer{
			ID:              id,
			Name:            strings.TrimSpace(ps.HostName),
			DNSName:         dnsName,
			OS:              strings.TrimSpace(ps.OS),
			IPv4:            v4,
			IPv6:            v6,
			Online:          ps.Online,
			LastSeenMs:      lastSeenMs,
			ExitNodeCapable: ps.ExitNodeOption,
			SubnetRoutes:    peerRouteStrings,
			Connection:      conn,
			ClientVersion:   b.peerVersion(id),
		})
	}

	sort.Slice(peers, func(i, j int) bool {
		if peers[i].Online != peers[j].Online {
			return peers[i].Online
		}
		ni := strings.ToLower(peers[i].Name)
		nj := strings.ToLower(peers[j].Name)
		if ni != nj {
			return ni < nj
		}
		return peers[i].ID < peers[j].ID
	})

	subnets := make([]string, 0, len(subnetSet))
	for r := range subnetSet {
		subnets = append(subnets, r)
	}
	sort.Strings(subnets)

	exitNodeID, exitNodeOnline := exitNodeState(st)

	b.updatePolicyFromStatus(st.BackendState == "Running", exitNodeID, exitNodeOnline, acceptedPrefixes, suffix, tailnetHosts)

	return BridgeState{
		BackendState:   st.BackendState,
		AuthURL:        authURL,
		ErrMessage:     errMsg,
		LoginFinished:  loginFinished,
		Hostname:       hostname,
		Account:        account,
		Tailnet:        tailnet,
		SelfIPv4:       selfV4,
		SelfIPv6:       selfV6,
		MagicDNSSuffix: suffix,
		ExitNodeID:     exitNodeID,
		ExitNodeOnline: exitNodeOnline,
		Health:         append([]string(nil), st.Health...),
		SubnetRoutes:   subnets,
		Version:        version.Short(),
		Peers:          peers,
	}
}

func addHostName(dst map[string]struct{}, shortName, dnsName string) {
	if s := strings.ToLower(strings.TrimSuffix(strings.TrimSpace(shortName), ".")); s != "" {
		dst[s] = struct{}{}
	}
	if d := strings.ToLower(strings.TrimSuffix(strings.TrimSpace(dnsName), ".")); d != "" {
		dst[d] = struct{}{}
	}
}

func extractPrimaryRoutes(ps *ipnstate.PeerStatus) []netip.Prefix {
	if ps == nil || ps.PrimaryRoutes == nil || ps.PrimaryRoutes.Len() == 0 {
		return nil
	}
	seen := map[netip.Prefix]struct{}{}
	out := make([]netip.Prefix, 0, ps.PrimaryRoutes.Len())
	for i := 0; i < ps.PrimaryRoutes.Len(); i++ {
		pfx := ps.PrimaryRoutes.At(i).Masked()
		if !pfx.IsValid() || pfx.Bits() == 0 {
			continue
		}
		if _, dup := seen[pfx]; dup {
			continue
		}
		seen[pfx] = struct{}{}
		out = append(out, pfx)
	}
	sort.Slice(out, func(i, j int) bool { return out[i].String() < out[j].String() })
	return out
}

func (b *Bridge) updatePolicyConfig(exitNodeID string, acceptRoutes bool) {
	b.policyMu.Lock()
	b.policy.exitNodeID = exitNodeID
	b.policy.acceptRoutes = acceptRoutes
	if exitNodeID == "" {
		b.policy.exitNodeOnline = false
	}
	b.policyMu.Unlock()
}

func (b *Bridge) updatePolicyExitNode(exitNodeID string) {
	b.policyMu.Lock()
	if b.policy.exitNodeID != exitNodeID {
		b.policy.exitNodeID = exitNodeID
		// Assume unavailable until status confirms the new exit node is online.
		b.policy.exitNodeOnline = false
	}
	b.policyMu.Unlock()
}

func (b *Bridge) updatePolicyAcceptRoutes(enabled bool) {
	b.policyMu.Lock()
	b.policy.acceptRoutes = enabled
	b.policyMu.Unlock()
}

func (b *Bridge) updatePolicyFromStatus(
	running bool,
	statusExitID string,
	statusExitOnline bool,
	subnets []netip.Prefix,
	suffix string,
	hosts map[string]struct{},
) {
	b.policyMu.Lock()
	desired := b.policy.exitNodeID
	if desired == "" {
		b.policy.exitNodeOnline = false
	} else {
		b.policy.exitNodeOnline = running && statusExitID == desired && statusExitOnline
	}
	b.policy.acceptedSubnets = subnets
	b.policy.magicDNSSuffix = suffix
	b.policy.tailnetHosts = hosts
	b.policyMu.Unlock()
}

func (b *Bridge) currentPolicy() exitNodePolicy {
	b.policyMu.RLock()
	p := b.policy
	b.policyMu.RUnlock()
	return p
}

// ---------------------------------------------------------------------------
// Listeners (SOCKS5 + DNS)

func (b *Bridge) startSocksLocked(port int, user, pass string) (int, error) {
	if b.socksLn != nil {
		return b.socksPort, nil
	}
	ln, err := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", port))
	if err != nil {
		return 0, wrapPortError("socks", port, err)
	}
	b.serveSocksLocked(ln, user, pass)
	return b.socksPort, nil
}

func (b *Bridge) serveSocksLocked(ln net.Listener, user, pass string) {
	b.socksLn = ln
	b.socksPort = ln.Addr().(*net.TCPAddr).Port
	b.socksUser = user
	b.socksPass = pass
	srv := &socks5.Server{
		Logf:     b.addLog,
		Username: user,
		Password: pass,
		Dialer:   b.dialSocks,
	}
	b.addLog("socks5 listening on 127.0.0.1:%d", b.socksPort)
	go func() {
		if err := srv.Serve(ln); err != nil && !errors.Is(err, net.ErrClosed) {
			b.addLog("socks5 serve stopped: %v", err)
		}
	}()
}

func (b *Bridge) stopSocksLocked() {
	if b.socksLn != nil {
		_ = b.socksLn.Close()
		b.socksLn = nil
		b.socksPort = 0
	}
}

func listenDNSAddrs(port int) (net.PacketConn, net.Listener, int, error) {
	pc, err := net.ListenPacket("udp", fmt.Sprintf("127.0.0.1:%d", port))
	if err != nil {
		return nil, nil, 0, wrapPortError("dns-udp", port, err)
	}
	actual := pc.LocalAddr().(*net.UDPAddr).Port
	ln, err := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", actual))
	if err != nil {
		_ = pc.Close()
		return nil, nil, 0, wrapPortError("dns-tcp", actual, err)
	}
	return pc, ln, actual, nil
}

func (b *Bridge) startDNSLocked(port int) (int, error) {
	if b.dnsUDP != nil {
		return b.dnsPort, nil
	}
	pc, ln, actual, err := listenDNSAddrs(port)
	if err != nil {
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

func (b *Bridge) dialSocks(ctx context.Context, network, addr string) (net.Conn, error) {
	b.mu.Lock()
	srv, lc, ctxBase := b.srv, b.lc, b.ctx
	b.mu.Unlock()
	if srv == nil || lc == nil || ctxBase == nil {
		return nil, errNotStarted
	}

	dialCtx, cancel := context.WithTimeout(ctx, dialTimeout)
	defer cancel()
	stopBridgeCancel := context.AfterFunc(ctxBase, cancel)
	defer stopBridgeCancel()

	host, port, err := net.SplitHostPort(addr)
	if err != nil {
		return nil, err
	}

	policy := b.currentPolicy()
	needResolve, err := checkExitNodeDial(policy, host)
	if err != nil {
		return nil, err
	}

	target := addr
	if needResolve {
		ips, resolveErr := b.lookupIP(dialCtx, srv, lc, "ip", host)
		if resolveErr != nil || len(ips) == 0 {
			return nil, errExitNodeUnavailable
		}
		var allowed netip.Addr
		for _, ip := range ips {
			if isAllowedIPWithoutExitNode(policy, ip) {
				allowed = ip.Unmap()
				break
			}
		}
		if !allowed.IsValid() {
			return nil, errExitNodeUnavailable
		}
		target = net.JoinHostPort(allowed.String(), port)
	}

	return srv.Dial(dialCtx, network, target)
}
