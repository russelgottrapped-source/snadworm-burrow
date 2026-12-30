package main

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"net/url"
	"os"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// exits is a Thumper with two devices, a website that counts its visitors, and beta's own proxy.
type exits struct {
	host, a, b *Worm
	site       *httptest.Server
	visits     atomic.Int32
	lookups    atomic.Int32 // names that a device resolved itself
	apps       *http.Client // beta's apps
	asked      atomic.Int32 // how often beta's owner was asked to decide
}

func newExits(t *testing.T) *exits {
	x := &exits{}
	x.site = httptest.NewServer(http.HandlerFunc(func(out http.ResponseWriter, r *http.Request) {
		x.visits.Add(1)
		if r.URL.Path == "/slow" {
			for r.Context().Err() == nil {
				fmt.Fprint(out, "word ")
				out.(http.Flusher).Flush()
				time.Sleep(20 * time.Millisecond)
			}
		}
		fmt.Fprint(out, "hello ", r.Host)
	}))
	t.Cleanup(func() { x.site.CloseClientConnections(); x.site.Close() })
	var addr string
	x.host, addr = thumper(t)
	x.a, _ = startWorm(t, "alpha")
	x.b, _ = startWorm(t, "beta")
	bring(t, x.host, addr, x.a)
	bring(t, x.host, addr, x.b)
	for _, w := range []*Worm{x.host, x.a, x.b} {
		w.public = func(a netip.Addr) bool { return a.IsLoopback() } // the test website stands in for the internet
		w.probes = []string{x.site.Listener.Addr().String()}
		w.dns.ask = func(_ context.Context, p []byte) ([]byte, error) {
			x.lookups.Add(1)
			_, _, end, _ := question(p)
			return reply(p, end, answerOK, netip.MustParseAddr("127.0.0.1")), nil
		}
	}
	x.b.alert = func(string) { x.asked.Add(1) }
	l, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { l.Close() })
	go x.b.serveProxy(l)
	x.apps = &http.Client{Timeout: 20 * time.Second, Transport: &http.Transport{DisableKeepAlives: true, Proxy: http.ProxyURL(&url.URL{Scheme: "http", Host: l.Addr().String()})}}
	return x
}

func (x *exits) named(name string) string {
	_, port, _ := net.SplitHostPort(x.site.Listener.Addr().String())
	return "http://" + name + ":" + port
}

func (x *exits) share(t *testing.T, w *Worm, upstream string) {
	t.Helper()
	if err := w.setOffers(true, false, upstream); err != nil {
		t.Fatal(err)
	}
	eventually(t, "beta hears of the Soundworm", func() bool { m, _ := x.b.network().find(w.key); return m.Exit })
}

func TestExit(t *testing.T) {
	x := newExits(t)
	if x.b.setExit(x.a.key) == nil {
		t.Error("used a device that does not share its internet")
	}
	x.share(t, x.a, "")
	x.share(t, x.host, "")
	if err := x.b.setExit(x.a.key); err != nil {
		t.Fatal(err)
	}
	if code, text := read(x.apps, x.named("site.example")); code != 200 || !strings.HasPrefix(text, "hello site.example") {
		t.Fatal(code, text)
	}
	if len(x.a.dns.recent) == 0 || x.a.dns.recent[0] != (Lookup{"beta", "site.example", false}) || len(x.b.dns.recent) != 0 {
		t.Error("the lookup was not made by the exit")
	}
	// CONNECT, as for every https site
	secure := httptest.NewTLSServer(http.HandlerFunc(func(out http.ResponseWriter, _ *http.Request) { fmt.Fprint(out, "secret") }))
	defer secure.Close()
	tr := x.apps.Transport.(*http.Transport).Clone()
	tr.TLSClientConfig = secure.Client().Transport.(*http.Transport).TLSClientConfig
	if code, text := read(&http.Client{Transport: tr, Timeout: 10 * time.Second}, secure.URL); code != 200 || text != "secret" {
		t.Error("https:", code, text)
	}
	// ad blocking on the exit
	x.a.dns.setAds(Ads{On: true, Block: []string{"ads.example"}})
	if code, text := read(x.apps, x.named("www.ads.example")); code != 502 || !strings.Contains(text, "Ad blocking") {
		t.Error("an ad got through:", code, text)
	}
	// the exit's own home network stays closed
	x.a.public = isPublic
	for _, inside := range []string{x.site.URL, x.named("inside.example"), "http://192.168.1.1", "http://router.local"} {
		if code, text := read(x.apps, inside); code != 502 || !strings.Contains(text, "home network") {
			t.Errorf("%s got %d %q", inside, code, text)
		}
	}
	x.a.public = x.b.public

	// switching ends what is still open through the old exit
	for _, next := range []string{x.host.key, ""} {
		r, err := x.apps.Get(x.named("site.example") + "/slow")
		if err != nil {
			t.Fatal(err)
		}
		io.ReadFull(r.Body, make([]byte, 20))
		if err := x.b.setExit(next); err != nil {
			t.Fatal(err)
		}
		ended := make(chan struct{})
		go func() { io.Copy(io.Discard, r.Body); close(ended) }()
		select {
		case <-ended:
		case <-time.After(5 * time.Second):
			t.Error("an old connection survived the switch")
		}
		r.Body.Close()
	}
	if code, _ := read(x.apps, x.named("direct.example")); code != 200 || x.b.dns.recent[0].Site != "direct.example" {
		t.Error("turning the exit off did not go back to this device's own internet:", code)
	}
	if x.asked.Load() != 0 {
		t.Error("asked the owner without a reason")
	}
}

func TestExitPauses(t *testing.T) {
	x := newExits(t)
	x.share(t, x.a, "")
	x.share(t, x.host, "") // a second one is there, and must not be used
	if err := x.b.setExit(x.a.key); err != nil {
		t.Fatal(err)
	}
	// a dead website is not a dead exit
	if code, text := read(x.apps, "http://127.0.0.1:1"); code != 502 || !strings.Contains(text, "The exit works") {
		t.Error(code, text)
	}
	if x.b.store.get().Paused != "" {
		t.Fatal("one dead website paused the exit")
	}
	x.a.setOffers(false, false, "")
	before := x.visits.Load()
	for range 3 {
		if code, text := read(x.apps, x.named("site.example")); code != 502 || !strings.Contains(text, "gone silent") {
			t.Error("without the exit:", code, text)
		}
	}
	s := x.b.store.get()
	if x.visits.Load() != before || s.Paused == "" || s.Exit != x.a.key || x.asked.Load() != 1 {
		t.Errorf("visits %d, asked %d, %+v", x.visits.Load()-before, x.asked.Load(), s.Paused)
	}
	// it stays paused when the exit returns, and after a restart, until the owner decides
	x.share(t, x.a, "")
	again, err := openStore(strings.TrimSuffix(x.b.store.path, "settings.json"), "beta")
	if err != nil || again.get().Paused == "" {
		t.Error("the pause did not survive a restart")
	}
	if code, _ := read(x.apps, x.named("site.example")); code != 502 || x.visits.Load() != before {
		t.Error("went on without asking")
	}
	if err := x.b.setExit(x.a.key); err != nil {
		t.Fatal(err)
	}
	if code, _ := read(x.apps, x.named("site.example")); code != 200 {
		t.Error("trying again did not work:", code)
	}
	// being thrown out of the network must not send traffic out directly either
	x.host.remove(x.b.key, "")
	eventually(t, "beta is out", func() bool { return x.b.store.get().Network == nil })
	before = x.visits.Load()
	own, far := len(x.b.dns.recent), x.a.dns.asked
	if code, _ := read(x.apps, x.named("site.example")); code != 502 || x.visits.Load() != before || x.b.store.get().Paused == "" {
		t.Errorf("after losing the network: code %d, visits %d, paused %q, own lookups %d to %d, exit lookups %d to %d", code, x.visits.Load()-before, x.b.store.get().Paused, own, len(x.b.dns.recent), far, x.a.dns.asked)
	}
	if err := x.b.setExit(""); err != nil {
		t.Fatal(err)
	}
	if code, _ := read(x.apps, x.named("site.example")); code != 200 {
		t.Error("turning the exit off did not end the pause:", code)
	}
}

// socks is a small SOCKS5 server that sends every name to the test website.
func socks(t *testing.T, x *exits) (l net.Listener, names chan string) {
	l, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { l.Close() })
	names = make(chan string, 100)
	go func() {
		for {
			c, err := l.Accept()
			if err != nil {
				return
			}
			go func() {
				head := make([]byte, 3)
				io.ReadFull(c, head)
				c.Write([]byte{5, 0})
				ask := make([]byte, 4)
				if _, err := io.ReadFull(c, ask); err != nil || ask[1] != 1 {
					c.Close()
					return
				}
				host := ""
				if ask[3] == 3 {
					size := make([]byte, 1)
					io.ReadFull(c, size)
					name := make([]byte, size[0])
					io.ReadFull(c, name)
					host = string(name)
				} else {
					ip := make([]byte, 4)
					io.ReadFull(c, ip)
					host = net.IP(ip).String()
				}
				io.ReadFull(c, make([]byte, 2))
				names <- host
				out, err := net.Dial("tcp", x.site.Listener.Addr().String())
				if err != nil || host == "dead.example" {
					c.Write([]byte{5, 1, 0, 1, 0, 0, 0, 0, 0, 0})
					c.Close()
					return
				}
				c.Write(binary.BigEndian.AppendUint16([]byte{5, 0, 0, 3, 4, 'h', 'o', 's', 't'}, 80))
				join(c, out)
			}()
		}
	}()
	return l, names
}

func TestExitThroughSocks(t *testing.T) {
	x := newExits(t)
	point, names := socks(t, x)
	if x.a.setOffers(true, false, "nonsense") == nil {
		t.Error("accepted a nonsense connection point")
	}
	if x.a.store.get().Upstream != "" {
		t.Error("the connection point must be empty at first")
	}
	x.share(t, x.a, point.Addr().String())
	if err := x.b.setExit(x.a.key); err != nil {
		t.Fatal(err)
	}
	for len(names) > 0 {
		<-names
	}
	if code, text := read(x.apps, x.named("hidden.example")); code != 200 || !strings.Contains(text, "hidden.example") {
		t.Fatal(code, text)
	}
	if got := <-names; got != "hidden.example" || x.lookups.Load() != 0 {
		t.Errorf("the connection point got %q, and %d names were looked up outside it", got, x.lookups.Load())
	}
	x.a.mu.Lock()
	x.a.lastGood = time.Time{}
	x.a.mu.Unlock()
	if code, text := read(x.apps, "http://dead.example"); code != 502 || !strings.Contains(text, "The exit works") {
		t.Error("one dead site:", code, text)
	}
	if code, _ := read(x.apps, "http://printer.local"); code != 502 {
		t.Error("a home name went into the connection point")
	}
	// the connection point stops: nothing may leave through the Soundworm's own internet instead
	point.Close()
	x.a.mu.Lock()
	x.a.lastGood = time.Time{}
	x.a.mu.Unlock()
	before := x.visits.Load()
	if code, _ := read(x.apps, x.named("second.example")); code != 502 {
		t.Error("answered without the connection point:", code)
	}
	if x.visits.Load() != before || x.lookups.Load() != 0 || !strings.Contains(x.b.store.get().Paused, "SOCKS5") {
		t.Errorf("visits %d, lookups %d, %q", x.visits.Load()-before, x.lookups.Load(), x.b.store.get().Paused)
	}
}

func TestLookupsThroughSoundworm(t *testing.T) {
	x := newExits(t)
	x.b.dns.ask = x.b.lookup
	x.a.dns.setAds(Ads{On: true, Block: []string{"ads.example"}})
	if x.b.setResolver(x.a.key) == nil {
		t.Error("used a device that does not offer it")
	}
	if err := x.a.setOffers(false, true, ""); err != nil {
		t.Fatal(err)
	}
	eventually(t, "beta hears of it", func() bool { m, _ := x.b.network().find(x.a.key); return m.Filter })
	if err := x.b.setResolver(x.a.key); err != nil {
		t.Fatal(err)
	}
	for site, want := range map[string]string{"ads.example": "0.0.0.0", "good.example": "127.0.0.1"} {
		if got := ask(t, x.b.dns, "ip4", site); got != want {
			t.Errorf("%s gave %q, want %q", site, got, want)
		}
	}
	if x.b.setOffers(false, true, "") == nil {
		t.Error("two Soundworms could ask each other in circles")
	}
	x.a.setOffers(false, false, "")
	eventually(t, "lookups stop with the Soundworm", func() bool { return ask(t, x.b.dns, "ip4", "other.example") == "failed" })
	if err := x.b.setResolver(""); err != nil {
		t.Fatal(err)
	}
	eventually(t, "everyone hears that it stopped", func() bool {
		m, _ := x.b.network().find(x.a.key)
		o, _ := x.a.network().find(x.a.key)
		return !m.Filter && !o.Filter
	})
}

// The exit and the ad blocker are two different devices.
func TestSeparateSoundworms(t *testing.T) {
	x := newExits(t)
	x.b.dns.ask = x.b.lookup
	x.share(t, x.a, "")
	x.host.dns.setAds(Ads{On: true, Block: []string{"ads.example"}})
	if err := x.host.setOffers(false, true, ""); err != nil {
		t.Fatal(err)
	}
	eventually(t, "beta hears of the blocker", func() bool { m, _ := x.b.network().find(x.host.key); return m.Filter && !m.Exit })
	if err := errors.Join(x.b.setExit(x.a.key), x.b.setResolver(x.host.key)); err != nil {
		t.Fatal(err)
	}
	if code, text := read(x.apps, x.named("www.ads.example")); code != 502 || !strings.Contains(text, "Ad blocking") {
		t.Error("the blocker was not asked:", code, text)
	}
	if x.lookups.Load() != 0 {
		t.Error("asking whether a site is blocked looked it up")
	}
	if code, _ := read(x.apps, x.named("good.example")); code != 200 || x.a.dns.recent[0].Site != "good.example" {
		t.Error("a good site through the exit gave", code)
	}
	if x.lookups.Load() != 1 {
		t.Error("only the exit should look the site up, but there were", x.lookups.Load())
	}
	// a silent blocker stops visits, but it is not the exit, so the exit is not paused
	x.host.setOffers(false, false, "")
	eventually(t, "the blocker is missed", func() bool {
		_, text := read(x.apps, x.named("next.example"))
		return strings.Contains(text, "gone quiet")
	})
	if x.b.store.get().Paused != "" || x.asked.Load() != 0 {
		t.Error("the exit was paused for the wrong reason")
	}
	x.b.setResolver("")
	if code, _ := read(x.apps, x.named("next.example")); code != 200 {
		t.Error("without a blocker:", code)
	}
}

// One device is both. When it goes, the owner has to be asked about the exit.
func TestOneSoundwormForBoth(t *testing.T) {
	x := newExits(t)
	x.b.dns.ask = x.b.lookup
	x.a.dns.setAds(Ads{On: true, Block: []string{"ads.example"}})
	if err := x.a.setOffers(true, true, ""); err != nil {
		t.Fatal(err)
	}
	eventually(t, "beta hears of it", func() bool { m, _ := x.b.network().find(x.a.key); return m.Exit && m.Filter })
	if err := errors.Join(x.b.setExit(x.a.key), x.b.setResolver(x.a.key)); err != nil {
		t.Fatal(err)
	}
	if code, text := read(x.apps, x.named("ads.example")); code != 502 || !strings.Contains(text, "Ad blocking") {
		t.Error("an ad got through:", code, text)
	}
	x.a.setOffers(false, false, "")
	if code, _ := read(x.apps, x.named("site.example")); code != 502 || x.b.store.get().Paused == "" || x.asked.Load() != 1 {
		t.Error("the owner was not asked:", code, x.b.store.get().Paused)
	}
	eventually(t, "everyone hears that it stopped", func() bool {
		m, _ := x.b.network().find(x.a.key)
		o, _ := x.a.network().find(x.a.key)
		return !m.Exit && !o.Exit
	})
}

func TestIsPublic(t *testing.T) {
	for text, want := range map[string]bool{"9.9.9.9": true, "192.168.1.1": false, "10.0.0.1": false, "127.0.0.1": false, "100.100.100.100": false,
		"169.254.169.254": false, "0.0.0.0": false, "224.0.0.1": false, "255.255.255.255": false, "198.18.0.1": false, "2606:4700::1": false, "::1": false} {
		if isPublic(netip.MustParseAddr(text)) != want {
			t.Errorf("%s: want %v", text, want)
		}
	}
}

func TestLists(t *testing.T) {
	var got, exempt []string
	readList(strings.NewReader("# title\n0.0.0.0 0.0.0.0\n0.0.0.0 One.example # why\n127.0.0.1 localhost\n127.0.0.1 two.example\n||three.example^\n||part.example/ads\nfour.example\n*.five.example\n.six.example\n! note\n@@||ok.example^\n1.2.3.4\n"),
		func(s string, allow bool) {
			if allow {
				exempt = append(exempt, s)
			} else {
				got = append(got, s)
			}
		})
	if strings.Join(got, " ") != "one.example two.example three.example four.example five.example six.example" {
		t.Error(got)
	}
	if strings.Join(exempt, " ") != "ok.example" {
		t.Error(exempt)
	}
	if l := listLink("https://github.com/me/lists/blob/main/dir/ads.txt"); l != "https://raw.githubusercontent.com/me/lists/main/dir/ads.txt" {
		t.Error(l)
	}
	d := testDNS(t)
	for _, bad := range []Ads{{Lists: []string{"http://plain.example/list"}}, {Lists: []string{"../../settings"}}, {Allow: []string{"not a site"}}} {
		if d.setAds(bad) == nil {
			t.Errorf("accepted %+v", bad)
		}
	}
	if err := d.setAds(Ads{On: true, Lists: []string{"ads", "https://example.com/list.txt"}, Block: []string{" https://Bad.example/page "}}); err != nil || d.store.get().Ads.Block[0] != "bad.example" {
		t.Error(err, d.store.get().Ads)
	}
	if strings.ContainsAny(d.listFile("https://example.com/../x")[len(d.dir)+1:], `/\:`) {
		t.Error("a link became a path")
	}
	if _, err := os.Stat(d.listFile("ads")); errors.Is(err, os.ErrNotExist) {
		t.Error("the built-in list moved")
	}
}

func TestPageChoosesExit(t *testing.T) {
	x := newExits(t)
	x.share(t, x.a, "")
	p, o := openPage(t, x.b)
	for _, path := range []string{"/exit", "/browse", "/resolver", "/offers", "/ads"} {
		if code, _ := o.call(path, `{}`, nil); code != 401 {
			t.Errorf("%s without signing in gave %d", path, code)
		}
	}
	if p.watched() {
		t.Error("watched before anyone signed in")
	}
	o.signIn()
	o.must("/exit", `{"key":"`+x.a.key+`"}`)
	x.a.setOffers(false, false, "")
	read(x.apps, x.named("site.example"))
	if s := o.must("/state", `{}`); s["exit"] != x.a.key || s["paused"] == "" || !p.watched() {
		t.Error("the page does not show the question:", s["exit"], s["paused"])
	}
	o.must("/exit", `{"key":""}`)
	if s := o.must("/state", `{}`); s["exit"] != "" || s["paused"] != "" {
		t.Error("turning it off:", s["exit"], s["paused"])
	}
	if code, _ := o.call("/offers", `{"exit":true,"upstream":"x"}`, nil); code != 400 {
		t.Error("a nonsense connection point gave", code)
	}
}
