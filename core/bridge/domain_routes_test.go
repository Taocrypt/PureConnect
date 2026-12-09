package main

import (
	"net"
	"testing"

	"github.com/mythologyli/zju-connect/client"
	"golang.org/x/net/dns/dnsmessage"
)

func TestDomainResourceRoutesByAddress(t *testing.T) {
	dm := newDomainMatcher(client.DomainResources{
		"portal.example.edu.cn": {{PortMin: 443, PortMax: 443, Protocol: "tcp"}, {PortMin: 80, PortMax: 80, Protocol: "tcp"}},
		"lib.example.com":      {{PortMin: 443, PortMax: 443, Protocol: "tcp"}},
	})
	dns := map[string][]net.IP{
		"portal.example.edu.cn": {net.ParseIP("192.0.2.74")},
		"other.example.edu.cn": {net.ParseIP("192.0.2.9")}, // not a domain resource
	}
	base := []client.IPResource{{IPMin: net.ParseIP("10.0.0.1"), IPMax: net.ParseIP("10.0.0.1"), PortMin: 1, PortMax: 65535, Protocol: "all"}}
	c := newCampusIndex(base, dm, staticDomainIPResources(dm, dns))

	if !c.match(net.ParseIP("192.0.2.74"), "tcp", 443) || !c.match(net.ParseIP("192.0.2.74"), "tcp", 80) {
		t.Fatal("static DNS mapping of a domain resource should route through VPN")
	}
	if c.match(net.ParseIP("192.0.2.74"), "tcp", 22) {
		t.Fatal("ports outside the domain resource must not match")
	}
	if c.match(net.ParseIP("192.0.2.9"), "tcp", 443) {
		t.Fatal("DNS entry that is not a domain resource must not match")
	}
	if !c.match(net.ParseIP("10.0.0.1"), "udp", 53) {
		t.Fatal("base IP resources must still match")
	}
	if c.match(net.ParseIP("198.51.100.7"), "tcp", 443) {
		t.Fatal("unknown address should not match before DNS")
	}
	if !c.learn("www.lib.example.com.", []net.IP{net.ParseIP("198.51.100.7")}) {
		t.Fatal("subdomain answer of a domain resource should be learned")
	}
	if !c.match(net.ParseIP("198.51.100.7"), "tcp", 443) {
		t.Fatal("learned address should route through VPN")
	}
	if c.learn("example.com.", []net.IP{net.ParseIP("198.51.100.8")}) {
		t.Fatal("parent domain must not match")
	}
}

func TestHostsAnswer(t *testing.T) {
	h := newHostsTable(map[string][]net.IP{"zh.example.edu.cn": {net.ParseIP("192.0.2.82")}})
	activeHosts.Store(&h)
	defer activeHosts.Store(nil)

	q := dnsmessage.NewBuilder(nil, dnsmessage.Header{ID: 7, RecursionDesired: true})
	_ = q.StartQuestions()
	_ = q.Question(dnsmessage.Question{Name: dnsmessage.MustNewName("ZH.example.edu.cn."), Type: dnsmessage.TypeA, Class: dnsmessage.ClassINET})
	query, _ := q.Finish()
	resp, ok := hostsAnswer(query)
	if !ok {
		t.Fatal("expected local answer")
	}
	var p dnsmessage.Parser
	hdr, err := p.Start(resp)
	if err != nil || hdr.ID != 7 || !hdr.Response {
		t.Fatalf("bad header %+v %v", hdr, err)
	}
	_ = p.SkipAllQuestions()
	ans, err := p.AllAnswers()
	if err != nil || len(ans) != 1 || net.IP(ans[0].Body.(*dnsmessage.AResource).A[:]).String() != "192.0.2.82" {
		t.Fatalf("bad answers %v %v", ans, err)
	}

	q2 := dnsmessage.NewBuilder(nil, dnsmessage.Header{ID: 8})
	_ = q2.StartQuestions()
	_ = q2.Question(dnsmessage.Question{Name: dnsmessage.MustNewName("www.example.org."), Type: dnsmessage.TypeA, Class: dnsmessage.ClassINET})
	query2, _ := q2.Finish()
	if _, ok := hostsAnswer(query2); ok {
		t.Fatal("unknown names must be relayed")
	}
}

func TestMergeRoutes(t *testing.T) {
	got := mergeRoutes([]string{"192.0.2.0/28"}, []client.IPResource{
		{IPMin: net.ParseIP("192.0.2.5")}, {IPMin: net.ParseIP("192.0.2.74")}, {IPMin: net.ParseIP("192.0.2.74")},
	})
	if len(got) != 2 || got[1] != "192.0.2.74/32" {
		t.Fatalf("got %v", got)
	}
}
