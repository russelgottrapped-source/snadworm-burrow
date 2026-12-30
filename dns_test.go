package main

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"testing"
	"time"
)

// ask uses Go's own DNS client, so our packets are read by something other than our code.
func ask(t *testing.T, d *DNS, network, site string) string {
	t.Helper()
	udp, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer udp.Close()
	go d.serveUDP(udp, func(netip.Addr) string { return "test" })
	return askAt(network, "udp", udp.LocalAddr().String(), site)
}

func askAt(network, by, addr, site string) string {
	r := net.Resolver{PreferGo: true, Dial: func(ctx context.Context, _, _ string) (net.Conn, error) {
		return (&net.Dialer{Timeout: time.Second}).DialContext(ctx, by, addr)
	}}
	ips, err := r.LookupNetIP(context.Background(), network, site+".")
	var de *net.DNSError
	switch {
	case errors.As(err, &de) && de.IsNotFound:
		return "missing"
	case err != nil:
		return "failed"
	}
	return ips[0].String()
}

func testDNS(t *testing.T) *DNS {
	dir := t.TempDir()
	store, err := openStore(dir, "KARL_VALPO")
	if err != nil {
		t.Fatal(err)
	}
	os.WriteFile(filepath.Join(dir, "list-ads.txt"), []byte("# list\n0.0.0.0 0.0.0.0\n0.0.0.0 ads.example\n"), 0o600)
	d := newDNS(store, dir)
	d.ask = func(context.Context, []byte) ([]byte, error) { return nil, errors.New("no internet in tests") }
	d.readLists()
	return d
}

func TestFilter(t *testing.T) {
	d := testDNS(t)
	expect := func(site, want string) {
		t.Helper()
		if got := ask(t, d, "ip4", site); got != want {
			t.Errorf("%s: got %q, want %q", site, got, want)
		}
	}
	// "failed" is what an allowed site gives here, because tests have no internet
	expect("ads.example", "0.0.0.0")
	expect("www.ads.example", "0.0.0.0")
	expect("notads.example", "failed")
	if got := ask(t, d, "ip6", "ads.example"); got != "::" {
		t.Errorf("IPv6 lookup of a blocked site gave %q", got)
	}
	d.store.change(func(s *Settings) error {
		s.Ads.Allow, s.Ads.Block = []string{"ads.example"}, []string{"bad.example"}
		return nil
	})
	expect("www.ads.example", "failed")
	expect("www.bad.example", "0.0.0.0")
	d.store.change(func(s *Settings) error { s.Ads.On = false; return nil })
	expect("bad.example", "failed")
	if d.recent[0] != (Lookup{"test", "bad.example", false}) || d.blocked != 4 {
		t.Errorf("live view is wrong: %+v, %d blocked", d.recent[0], d.blocked)
	}
}

// TestExceptions covers the AdGuard-style additions: @@ exceptions in a list un-block a site, wildcard
// rules block subdomains, and a user rule written in AdGuard syntax is cleaned to a plain domain.
func TestExceptions(t *testing.T) {
	dir := t.TempDir()
	store, err := openStore(dir, "KARL_VALPO")
	if err != nil {
		t.Fatal(err)
	}
	os.WriteFile(filepath.Join(dir, "list-ads.txt"), []byte("||bad.example^\n||ads.good.example^\n@@||good.example^\n*.wild.example\n"), 0o600)
	d := newDNS(store, dir)
	d.readLists()
	ads := Ads{On: true}
	for site, want := range map[string]bool{
		"bad.example": true, "sub.bad.example": true,
		"good.example": false, "ads.good.example": false, // exception on the parent wins over the block
		"sub.wild.example": true, "other.example": false,
	} {
		if got := d.isBlocked(site, ads); got != want {
			t.Errorf("%s: blocked=%v, want %v", site, got, want)
		}
	}
	if err := d.setAds(Ads{On: true, Block: []string{"||ads.example.com^"}, Allow: []string{"*.safe.example"}}); err != nil {
		t.Fatal(err)
	}
	if b, a := d.store.get().Ads.Block, d.store.get().Ads.Allow; b[0] != "ads.example.com" || a[0] != "safe.example" {
		t.Errorf("rules cleaned to block %q, allow %q", b, a)
	}
}

func TestOwnNames(t *testing.T) {
	d := testDNS(t)
	if got := ask(t, d, "ip4", "karl-valpo.snadworm46797.scales"); got != "missing" {
		t.Errorf("a name without a network gave %q", got)
	}
	d.store.change(func(s *Settings) error {
		s.Network = &Network{ID: "46797", Services: []Service{{Name: "laptop"}}}
		return nil
	})
	for site, want := range map[string]string{"snadworm46797.scales": "missing", "Laptop.SnadWorm46797.scales": "127.0.0.77",
		"nobody.snadworm46797.scales": "missing", "laptop.snadworm11111.scales": "missing"} {
		if got := ask(t, d, "ip4", site); got != want {
			t.Errorf("%s: got %q, want %q", site, got, want)
		}
	}
	if len(d.recent) != 0 {
		t.Error("our own names must not show up as visited websites")
	}
}

func FuzzQuestion(f *testing.F) {
	f.Add([]byte("\x00\x07\x01\x00\x00\x01\x00\x00\x00\x00\x00\x00\x03ads\x07example\x00\x00\x01\x00\x01"))
	f.Add(make([]byte, 17))
	f.Add([]byte{0, 7, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0xc0, 12, 0, 0, 0, 0, 0})
	f.Fuzz(func(t *testing.T, packet []byte) {
		if _, _, end, ok := question(packet); ok { // must never read outside the packet
			reply(packet, end, answerOK, selfAddr)
		}
	})
}

func TestDNSOverTCP(t *testing.T) {
	d := testDNS(t)
	tcp, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer tcp.Close()
	go d.serveTCP(tcp, func(netip.Addr) string { return "test" })
	if got := askAt("ip4", "tcp", tcp.Addr().String(), "ads.example"); got != "0.0.0.0" {
		t.Errorf("over TCP came %q", got)
	}
}

// Needs the internet, so it only runs when asked for: SNADWORM_LIVE=1 go test -run Live
func TestLive(t *testing.T) {
	if os.Getenv("SNADWORM_LIVE") == "" {
		t.Skip("set SNADWORM_LIVE=1 to use the real internet")
	}
	d := testDNS(t)
	d.ask = d.askUpstream
	for range 2 {
		if got := ask(t, d, "ip4", "example.com"); got == "failed" || got == "missing" {
			t.Errorf("example.com gave %q", got)
		}
	}
	os.Remove(d.listFile("ads"))
	if err := d.fetchLists(); err != nil || len(d.sites) < 50_000 {
		t.Errorf("real blocklist: %d sites, %v", len(d.sites), err)
	}
	if got := ask(t, d, "ip4", "doubleclick.net"); got != "0.0.0.0" {
		t.Errorf("doubleclick.net gave %q", got)
	}
}
