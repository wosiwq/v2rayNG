package tsbridge

import (
	"context"
	"encoding/binary"
	"errors"
	"net"
	"net/netip"
	"strings"
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"tailscale.com/client/local"
	"tailscale.com/tsnet"
)

const (
	dnsQueryTimeout = 10 * time.Second
	dnsTCPTimeout   = 15 * time.Second
	dnsAnswerTTL    = 5
)

// dnsTypeString maps a DNS RR type to the query string accepted by Tailscale's
// localapi QueryDNS endpoint ("A", not "TypeA").
func dnsTypeString(t dnsmessage.Type) (string, bool) {
	switch t {
	case dnsmessage.TypeA:
		return "A", true
	case dnsmessage.TypeAAAA:
		return "AAAA", true
	case dnsmessage.TypeALL:
		return "ALL", true
	case dnsmessage.TypeCNAME:
		return "CNAME", true
	case dnsmessage.TypeHINFO:
		return "HINFO", true
	case dnsmessage.TypeMINFO:
		return "MINFO", true
	case dnsmessage.TypeMX:
		return "MX", true
	case dnsmessage.TypeNS:
		return "NS", true
	case dnsmessage.TypeOPT:
		return "OPT", true
	case dnsmessage.TypePTR:
		return "PTR", true
	case dnsmessage.TypeSOA:
		return "SOA", true
	case dnsmessage.TypeSRV:
		return "SRV", true
	case dnsmessage.TypeTXT:
		return "TXT", true
	case dnsmessage.TypeWKS:
		return "WKS", true
	default:
		return "", false
	}
}

// rewriteDNSResponse rewrites the wire DNS response from localapi so its ID
// matches the client request and the Question section is always preserved.
func rewriteDNSResponse(raw []byte, req dnsmessage.Message) ([]byte, error) {
	if len(raw) < 12 {
		return nil, errors.New("dns response too short")
	}
	var msg dnsmessage.Message
	if err := msg.Unpack(raw); err == nil {
		msg.Header.ID = req.Header.ID
		msg.Header.Response = true
		msg.Header.OpCode = req.Header.OpCode
		msg.Header.RecursionDesired = req.Header.RecursionDesired
		msg.Header.RecursionAvailable = true
		if len(msg.Questions) == 0 && len(req.Questions) > 0 {
			msg.Questions = req.Questions
		}
		if packed, packErr := msg.Pack(); packErr == nil {
			return packed, nil
		}
	}
	// Preserve unknown RR types by patching the 16-bit transaction ID in place.
	out := append([]byte(nil), raw...)
	binary.BigEndian.PutUint16(out[:2], req.Header.ID)
	return out, nil
}

// buildDNSReply constructs a response keeping the original Question section.
func buildDNSReply(req dnsmessage.Message, rcode dnsmessage.RCode, answers []dnsmessage.Resource) []byte {
	resp := dnsmessage.Message{
		Header: dnsmessage.Header{
			ID:                 req.Header.ID,
			Response:           true,
			OpCode:             req.Header.OpCode,
			RecursionDesired:   req.Header.RecursionDesired,
			RecursionAvailable: true,
			RCode:              rcode,
		},
		Questions: req.Questions,
		Answers:   answers,
	}
	out, err := resp.Pack()
	if err != nil {
		return nil
	}
	return out
}

// packAddressAnswer builds an A/AAAA reply, returning NODATA when the name
// exists (ips non-empty) but has no record for the requested address family.
func packAddressAnswer(req dnsmessage.Message, question dnsmessage.Question, ips []netip.Addr) []byte {
	var answers []dnsmessage.Resource
	for _, rawIP := range ips {
		ip := rawIP.Unmap()
		hdr := dnsmessage.ResourceHeader{
			Name:  question.Name,
			Class: dnsmessage.ClassINET,
			TTL:   dnsAnswerTTL,
		}
		if question.Type == dnsmessage.TypeA && ip.Is4() {
			hdr.Type = dnsmessage.TypeA
			answers = append(answers, dnsmessage.Resource{
				Header: hdr,
				Body:   &dnsmessage.AResource{A: ip.As4()},
			})
		} else if question.Type == dnsmessage.TypeAAAA && ip.Is6() {
			hdr.Type = dnsmessage.TypeAAAA
			answers = append(answers, dnsmessage.Resource{
				Header: hdr,
				Body:   &dnsmessage.AAAAResource{AAAA: ip.As16()},
			})
		}
	}
	if len(answers) == 0 {
		if len(ips) > 0 {
			return buildDNSReply(req, dnsmessage.RCodeSuccess, nil)
		}
		return buildDNSReply(req, dnsmessage.RCodeNameError, nil)
	}
	return buildDNSReply(req, dnsmessage.RCodeSuccess, answers)
}

func (b *Bridge) answerDNS(query []byte) []byte {
	var req dnsmessage.Message
	if err := req.Unpack(query); err != nil {
		return nil
	}
	if len(req.Questions) == 0 {
		return nil
	}
	question := req.Questions[0]

	b.mu.Lock()
	lc, srv := b.lc, b.srv
	ctxBase := b.ctx
	b.mu.Unlock()
	if srv == nil || lc == nil || ctxBase == nil {
		return buildDNSReply(req, dnsmessage.RCodeServerFailure, nil)
	}

	typeStr, ok := dnsTypeString(question.Type)
	if !ok {
		// Return NODATA for unsupported RR types (e.g. HTTPS/SVCB) so resolvers
		// do not stall retrying on SERVFAIL.
		return buildDNSReply(req, dnsmessage.RCodeSuccess, nil)
	}

	ctx, cancel := context.WithTimeout(ctxBase, dnsQueryTimeout)
	defer cancel()

	qName := question.Name.String()
	raw, _, err := lc.QueryDNS(ctx, qName, typeStr)
	if err == nil && len(raw) >= 12 {
		if expanded := b.tryMagicDNSShortName(ctx, lc, req, question, raw, typeStr); len(expanded) > 0 {
			return expanded
		}
		if rewritten, rwErr := rewriteDNSResponse(raw, req); rwErr == nil {
			return rewritten
		}
	}

	if question.Type == dnsmessage.TypeA || question.Type == dnsmessage.TypeAAAA {
		return b.fallbackLookupAddress(ctx, srv, lc, req, question)
	}

	if err != nil {
		b.addLog("dns %s %s failed: %v", qName, typeStr, err)
	}
	return buildDNSReply(req, dnsmessage.RCodeServerFailure, nil)
}

// tryMagicDNSShortName expands single-label queries (e.g. "nas.") using the
// active MagicDNS suffix when a bare query returns NXDOMAIN.
func (b *Bridge) tryMagicDNSShortName(
	ctx context.Context,
	lc *local.Client,
	req dnsmessage.Message,
	question dnsmessage.Question,
	initialRaw []byte,
	typeStr string,
) []byte {
	var initial dnsmessage.Message
	if err := initial.Unpack(initialRaw); err != nil || initial.Header.RCode != dnsmessage.RCodeNameError {
		return nil
	}
	bare := strings.TrimSuffix(question.Name.String(), ".")
	if bare == "" || strings.Contains(bare, ".") {
		return nil
	}
	suffix := b.currentPolicy().magicDNSSuffix
	if suffix == "" {
		return nil
	}
	fqdn := bare + "." + suffix + "."
	raw, _, err := lc.QueryDNS(ctx, fqdn, typeStr)
	if err != nil || len(raw) < 12 {
		return nil
	}
	var msg dnsmessage.Message
	if err := msg.Unpack(raw); err != nil || msg.Header.RCode != dnsmessage.RCodeSuccess {
		return nil
	}
	for i := range msg.Answers {
		msg.Answers[i].Header.Name = question.Name
	}
	return buildDNSReply(req, dnsmessage.RCodeSuccess, msg.Answers)
}

func (b *Bridge) fallbackLookupAddress(
	ctx context.Context,
	srv *tsnet.Server,
	lc *local.Client,
	req dnsmessage.Message,
	question dnsmessage.Question,
) []byte {
	name := strings.TrimSuffix(question.Name.String(), ".")
	ips, err := b.lookupIP(ctx, srv, lc, "ip", name)
	if err == nil {
		return packAddressAnswer(req, question, ips)
	}
	var dnsErr *net.DNSError
	if errors.As(err, &dnsErr) && dnsErr.IsNotFound {
		return buildDNSReply(req, dnsmessage.RCodeNameError, nil)
	}
	b.addLog("dns fallback %s %s failed: %v", name, question.Type, err)
	return buildDNSReply(req, dnsmessage.RCodeServerFailure, nil)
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
			for {
				_ = c.SetDeadline(time.Now().Add(dnsTCPTimeout))
				var lenBuf [2]byte
				if _, err := ioReadFull(c, lenBuf[:]); err != nil {
					return
				}
				l := int(binary.BigEndian.Uint16(lenBuf[:]))
				if l <= 0 || l > 65535 {
					return
				}
				query := make([]byte, l)
				if _, err := ioReadFull(c, query); err != nil {
					return
				}
				resp := b.answerDNS(query)
				if len(resp) == 0 {
					return
				}
				_ = c.SetDeadline(time.Now().Add(dnsTCPTimeout))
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
