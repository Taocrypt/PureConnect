package main

// Domain resources for packet-level routing (Android VpnService).
//
// Upstream routes domain resources in its dialer: a hostname that matches a
// server-issued domain resource is resolved and sent to the tunnel whatever
// IP it resolves to. The Android pump only sees IP packets, so a site that
// the server lists by name only (e.g. "portal.example.edu.cn", with no IP
// resource covering its address) used to fall through to the external proxy
// or direct. The official client avoids that with two things we mirror here:
//
//   - the rclist <Dns data="id:host:ip"> table acts as a hosts file, so those
//     names resolve to the listed address even when public DNS has no record;
//   - every address a domain resource resolves to is routed into the tunnel
//     with that resource's ports and protocol.

import (
	"net"
	"strings"
	"sync"
	"sync/atomic"

	"github.com/mythologyli/zju-connect/client"
	"github.com/mythologyli/zju-connect/internal/ipresource"
	"golang.org/x/net/dns/dnsmessage"
)

// domainMatcher matches hostnames against server domain resources with the
// same suffix rules as upstream's resolver (exact name or a dot boundary).
type domainMatcher struct {
	res client.DomainResources // normalized keys
}

func normHost(h string) string {
	h = strings.ToLower(strings.TrimSpace(h))
	h = strings.TrimSuffix(h, ".")
	return strings.TrimPrefix(h, "*.")
}

func newDomainMatcher(res client.DomainResources) *domainMatcher {
	m := &domainMatcher{res: client.DomainResources{}}
	for d, list := range res {
		n := normHost(d)
		if n == "" || net.ParseIP(n) != nil {
			continue
		}
		m.res[n] = append(m.res[n], list...)
	}
	return m
}

func (m *domainMatcher) match(host string) []client.DomainResource {
	if m == nil || len(m.res) == 0 {
		return nil
	}
	h := normHost(host)
	var out []client.DomainResource
	for {
		if l, ok := m.res[h]; ok {
			out = append(out, l...)
		}
		i := strings.IndexByte(h, '.')
		if i < 0 {
			break
		}
		h = h[i+1:]
		if !strings.Contains(h, ".") {
			break // never match a bare TLD
		}
	}
	return out
}

// domainIPResources turns resolved addresses of a domain resource into IP
// resources with the domain resource's ports and protocol.
func domainIPResources(ips []net.IP, list []client.DomainResource) []client.IPResource {
	var out []client.IPResource
	for _, ip := range ips {
		ip4 := ip.To4()
		if ip4 == nil {
			continue
		}
		for _, d := range list {
			out = append(out, client.IPResource{
				IPMin: ip4, IPMax: ip4,
				PortMin: d.PortMin, PortMax: d.PortMax, Protocol: d.Protocol,
			})
		}
	}
	return out
}

// staticDomainIPResources maps the rclist DNS table through the domain
// resources: every listed host that is a domain resource contributes its
// listed addresses.
func staticDomainIPResources(dm *domainMatcher, dns map[string][]net.IP) []client.IPResource {
	var out []client.IPResource
	for host, ips := range dns {
		if l := dm.match(host); len(l) > 0 {
			out = append(out, domainIPResources(ips, l)...)
		}
	}
	return out
}

// hostsLookup answers from the rclist DNS table (case-insensitive).
type hostsTable map[string][]net.IP

func newHostsTable(dns map[string][]net.IP) hostsTable {
	t := hostsTable{}
	for h, ips := range dns {
		n := normHost(h)
		if n == "" || net.ParseIP(n) != nil {
			continue
		}
		for _, ip := range ips {
			if ip4 := ip.To4(); ip4 != nil {
				t[n] = append(t[n], ip4)
			}
		}
	}
	return t
}

func (t hostsTable) lookup(host string) []net.IP { return t[normHost(host)] }

// campusIndex is the pump's IP whitelist: the server IP resources plus the
// addresses domain resources resolved to, growing as DNS answers are seen.
type campusIndex struct {
	cur   atomic.Pointer[ipresource.Index]
	mu    sync.Mutex
	base  []client.IPResource
	extra []client.IPResource
	seen  map[string]bool // ip|port range|proto already added
	dm    *domainMatcher
}

func newCampusIndex(base []client.IPResource, dm *domainMatcher, static []client.IPResource) *campusIndex {
	c := &campusIndex{base: base, dm: dm, seen: map[string]bool{}}
	c.addLocked(static)
	c.rebuild()
	return c
}

func resKey(r client.IPResource) string {
	return r.IPMin.String() + "|" + itoa(int64(r.PortMin)) + "-" + itoa(int64(r.PortMax)) + "|" + r.Protocol
}

func (c *campusIndex) addLocked(list []client.IPResource) bool {
	added := false
	for _, r := range list {
		k := resKey(r)
		if c.seen[k] {
			continue
		}
		c.seen[k] = true
		c.extra = append(c.extra, r)
		added = true
	}
	return added
}

func (c *campusIndex) rebuild() {
	all := make([]client.IPResource, 0, len(c.base)+len(c.extra))
	all = append(all, c.base...)
	all = append(all, c.extra...)
	c.cur.Store(ipresource.New(all))
}

func (c *campusIndex) index() *ipresource.Index {
	if c == nil {
		return nil
	}
	return c.cur.Load()
}

// learn records that host resolved to ips; addresses of domain resources
// join the whitelist. Reports whether anything new was added.
func (c *campusIndex) learn(host string, ips []net.IP) bool {
	if c == nil {
		return false
	}
	l := c.dm.match(host)
	if len(l) == 0 {
		return false
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if !c.addLocked(domainIPResources(ips, l)) {
		return false
	}
	c.rebuild()
	return true
}

func (c *campusIndex) match(ip net.IP, proto string, port int) bool {
	idx := c.index()
	if idx == nil {
		return false
	}
	_, ok := idx.Match(ip, proto, port)
	return ok
}

// dnsLearnHook is called with every A answer the pump or the fallback DNS
// relay sees (set while an Android session runs).
var dnsLearnHook atomic.Pointer[func(host string, ips []net.IP)]

func notifyDNSAnswer(host string, ips []net.IP) {
	if f := dnsLearnHook.Load(); f != nil && len(ips) > 0 {
		(*f)(host, ips)
	}
}

// activeHosts is the rclist DNS table of the running Android session.
var activeHosts atomic.Pointer[hostsTable]

// hostsAnswer builds a reply to an A query for a name in the rclist DNS
// table, like the official client's hosts entries. ok=false: relay as usual.
func hostsAnswer(query []byte) ([]byte, bool) {
	t := activeHosts.Load()
	if t == nil || len(*t) == 0 {
		return nil, false
	}
	var p dnsmessage.Parser
	h, err := p.Start(query)
	if err != nil || h.Response {
		return nil, false
	}
	q, err := p.Question()
	if err != nil || q.Class != dnsmessage.ClassINET {
		return nil, false
	}
	ips := t.lookup(q.Name.String())
	if len(ips) == 0 {
		return nil, false
	}
	if q.Type != dnsmessage.TypeA && q.Type != dnsmessage.TypeAAAA {
		return nil, false
	}
	b := dnsmessage.NewBuilder(make([]byte, 0, 512), dnsmessage.Header{
		ID: h.ID, Response: true, RecursionDesired: h.RecursionDesired,
		RecursionAvailable: true, Authoritative: true,
	})
	b.EnableCompression()
	if err := b.StartQuestions(); err != nil {
		return nil, false
	}
	if err := b.Question(q); err != nil {
		return nil, false
	}
	if err := b.StartAnswers(); err != nil {
		return nil, false
	}
	// AAAA: empty answer so the client falls back to the IPv4 address,
	// which is the one the tunnel can carry.
	if q.Type == dnsmessage.TypeA {
		seen := map[string]bool{}
		for _, ip := range ips {
			if seen[ip.String()] {
				continue
			}
			seen[ip.String()] = true
			var a [4]byte
			copy(a[:], ip.To4())
			if err := b.AResource(dnsmessage.ResourceHeader{Name: q.Name, Class: dnsmessage.ClassINET, TTL: 60}, dnsmessage.AResource{A: a}); err != nil {
				return nil, false
			}
		}
	}
	out, err := b.Finish()
	if err != nil {
		return nil, false
	}
	return out, true
}

// mergeRoutes adds /32 routes for static domain-resource addresses not
// already covered by the session's routes (Android split tunnel).
func mergeRoutes(routes []string, extra []client.IPResource) []string {
	var nets []*net.IPNet
	for _, r := range routes {
		if _, n, err := net.ParseCIDR(r); err == nil {
			nets = append(nets, n)
		}
	}
	seen := map[string]bool{}
outer:
	for _, r := range extra {
		ip := r.IPMin.To4()
		if ip == nil || seen[ip.String()] {
			continue
		}
		seen[ip.String()] = true
		for _, n := range nets {
			if n.Contains(ip) {
				continue outer
			}
		}
		routes = append(routes, ip.String()+"/32")
	}
	return routes
}
