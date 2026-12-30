package main

import (
	"bytes"
	"context"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"testing"
	"time"
)

func TestGuestsLeaveOnTime(t *testing.T) {
	host, addr := thumper(t)
	a, _ := startWorm(t, "alpha")
	if err := a.join(t.Context(), addr); err != nil {
		t.Fatal(err)
	}
	eventually(t, "a code", func() bool { return host.waiting() != nil })
	code := host.waiting().Code
	if host.guestFor(code, 400) == nil {
		t.Error("a guest for 400 days")
	}
	if err := host.guestFor(code, 7); err != nil {
		t.Fatal(err)
	}
	a.decide(code, true)
	host.decide(code, true)
	eventually(t, "the guest is online", func() bool { return online(host, a.key) })
	m, _ := host.network().find(a.key)
	if left := time.Until(time.UnixMilli(m.Until)); left < 6*24*time.Hour || left > 7*24*time.Hour {
		t.Error("the guest may stay for", left)
	}
	if host.setRole(a.key, "backup", ownerOf(host)) == nil {
		t.Error("a guest became a backup Thumper")
	}
	host.look()
	if !online(host, a.key) {
		t.Fatal("the guest was sent away too early")
	}
	host.store.edit(func(s *Settings) error {
		for i := range s.Network.Members {
			if s.Network.Members[i].Key == a.key {
				s.Network.Members[i].Until = 1
			}
		}
		return nil
	})
	if (use{key: a.key}).allowed(host.store.get(), host.key) {
		t.Error("an expired guest is still allowed")
	}
	host.look()
	eventually(t, "the guest is out", func() bool { return a.store.get().Network == nil })
}

func TestAlerts(t *testing.T) {
	host, addr := thumper(t)
	a, _ := startWorm(t, "alpha")
	bring(t, host, addr, a)
	app := httptest.NewServer(http.NotFoundHandler())
	port := app.Listener.Addr().(*net.TCPAddr).Port
	if err := host.setService(Service{Name: "movies", Device: a.key, Port: port, Everyone: true}, false); err != nil {
		t.Fatal(err)
	}
	eventually(t, "alpha hears of it", func() bool { return isService(a.store.get().Network, "movies") })
	var told []string
	host.notify = func(text string) { told = append(told, text) }
	round := func() {
		a.look()
		time.Sleep(50 * time.Millisecond) // the news travels to the Thumper
		host.look()
	}
	for range 4 {
		round()
	}
	if len(told) > 0 {
		t.Fatal("alerts while all is well:", told)
	}
	app.Close()
	round()
	round()
	if len(told) > 0 {
		t.Error("an alert after a short hiccup:", told)
	}
	for range 4 {
		round()
	}
	if len(told) != 1 || !strings.Contains(told[0], "movies on alpha stopped") {
		t.Fatal("told", told)
	}
	l, err := net.Listen("tcp4", app.Listener.Addr().String())
	if err != nil {
		t.Skip("the port was taken meanwhile")
	}
	defer l.Close()
	round()
	if len(told) != 2 || !strings.Contains(told[1], "works again") {
		t.Error("told", told)
	}
	host.store.change(func(s *Settings) error { s.NoPopups = true; return nil })
	host.tellOwner("quiet", true)
	if len(told) != 2 || host.alerts[0].Text != "quiet" {
		t.Error("popups are off, but it told", told)
	}
}

func TestLinkedNetworks(t *testing.T) {
	app := httptest.NewServer(http.HandlerFunc(func(out http.ResponseWriter, r *http.Request) { io.WriteString(out, "film") }))
	defer app.Close()
	one, _ := thumper(t)
	two, addr := thumper(t)
	b, _ := startWorm(t, "beta") // the service runs on an ordinary device in the second network
	bring(t, two, addr, b)
	if b.link(t.Context(), addr) == nil || two.link(t.Context(), addr) == nil {
		t.Error("linked an ordinary device, or a network with itself")
	}
	if err := one.link(t.Context(), addr); err != nil {
		t.Fatal(err)
	}
	eventually(t, "a code", func() bool { return two.waiting() != nil })
	if p := two.waiting(); !p.Link || p.Name != "snadworm"+one.network().ID || p.Code != one.waiting().Code {
		t.Fatalf("%+v", p)
	}
	one.decide(one.waiting().Code, true)
	two.decide(two.waiting().Code, true)
	linked := func(w *Worm) bool { return len(w.store.get().Links) == 1 }
	eventually(t, "both are linked", func() bool { return linked(one) && linked(two) })
	if len(one.network().Members) != 1 || len(two.network().Members) != 2 {
		t.Error("linking mixed the device lists")
	}

	movies := Service{Name: "movies", Device: b.key, Port: app.Listener.Addr().(*net.TCPAddr).Port}
	two.setService(movies, false)
	if two.share(one.key, []string{"movies"}) == nil {
		t.Error("shared a service that the Thumper itself may not open")
	}
	movies.Allow = []string{two.key}
	two.setService(movies, true)
	eventually(t, "beta hears of it", func() bool { v, _ := b.store.get().Network.service("movies"); return v.allows(two.key) })
	if names, err := one.theirs(two.key); err != nil || len(names) != 0 {
		t.Error("before sharing:", names, err)
	}
	link, _ := one.store.get().link(two.key)
	if c, err := one.askLink(link, msg{Type: "linked", Name: "movies"}); err == nil {
		c.Close()
		t.Error("got in before it was shared")
	}
	if err := two.share(one.key, []string{"movies"}); err != nil {
		t.Fatal(err)
	}
	if names, _ := one.theirs(two.key); !slices.Equal(names, []string{"movies"}) {
		t.Error("theirs:", names)
	}
	if err := one.setDoor(two.key, "movies", true); err != nil {
		t.Fatal(err)
	}
	name := "movies-" + two.network().ID
	web := browser(t, one)
	if code, text := read(web, one.url(name)); code != 200 || text != "film" {
		t.Error("through the link:", code, text)
	}
	if two.link(t.Context(), addr); one.share(two.key, []string{name}) == nil {
		t.Error("passed on a service of the other network")
	}
	one.checkApps()
	if len(one.down[one.key]) > 0 {
		t.Error("a working door counts as down")
	}

	stranger, _ := thumper(t)
	if c, err := stranger.askLink(Link{Key: two.key, Addrs: []string{addr}}, msg{Type: "linked", Name: "movies"}); err == nil {
		c.Close()
		t.Error("a stranger used the link")
	}
	two.share(one.key, nil)
	one.checkApps()
	if !slices.Contains(one.down[one.key], name) {
		t.Error("a door that no longer leads anywhere counts as working")
	}
	if code, _ := read(web, one.url(name)); code != 502 {
		t.Error("still open after it was not shared any more:", code)
	}
	if err := two.unlink(one.key); err != nil {
		t.Fatal(err)
	}
	eventually(t, "the other side hears of it", func() bool { return !linked(one) && !isService(one.store.get().Network, name) && len(one.doors) == 0 })
}

func TestSendFile(t *testing.T) {
	host, addr := thumper(t)
	a, _ := startWorm(t, "alpha")
	bring(t, host, addr, a)
	host.inbox = filepath.Join(t.TempDir(), "in")
	film := bytes.Repeat([]byte("spice "), 300_000)
	for _, want := range []string{"film.txt", "film (2).txt"} { // the second one must not replace the first
		if err := a.sendFile(t.Context(), host.key, `..\..\film.txt`, int64(len(film)), bytes.NewReader(film)); err != nil {
			t.Fatal(err)
		}
		if got, err := os.ReadFile(filepath.Join(host.inbox, want)); err != nil || !bytes.Equal(got, film) {
			t.Error(want, len(got), err)
		}
	}
	if a.sendFile(t.Context(), host.key, "half", 100, strings.NewReader("too short")) == nil {
		t.Error("half a file counts as sent")
	}
	eventually(t, "nothing is left of it", func() bool { all, _ := os.ReadDir(host.inbox); return len(all) == 2 })
	_, o := openPage(t, a)
	o.signIn()
	send := func(token string) int {
		code, _ := o.call("/send", "hello", func(r *http.Request) {
			r.Header.Set("X-Burrow", token)
			r.Header.Set("X-To", host.key)
			r.Header.Set("X-Name", "caf%C3%A9.txt")
		})
		return code
	}
	if send("") != 401 || send(o.token) != 200 {
		t.Error("sending from the page")
	}
	if got, _ := os.ReadFile(filepath.Join(host.inbox, "café.txt")); string(got) != "hello" {
		t.Errorf("from the page: %q", got)
	}
	host.store.change(func(s *Settings) error { s.NoFiles = true; return nil })
	if send(o.token) == 200 {
		t.Error("sent a file to a device that wants none")
	}
	for bad, want := range map[string]string{"": "file-", "../../x": "x", `C:\a\b.txt`: "b.txt", "..": "file-", "a\u202Egpj.exe": "a_gpj.exe", ".bashrc": "bashrc", "a:b": "a_b"} {
		if got := cleanFile(bad); got != want {
			t.Errorf("%q became %q", bad, got)
		}
	}
}

func TestFindThumpers(t *testing.T) {
	host, addr := thumper(t)
	a, _ := startWorm(t, "alpha")
	free, err := net.ListenPacket("udp4", "127.0.0.1:0") // the TCP port's number can be reserved for UDP, such as by WSL
	if err != nil {
		t.Fatal(err)
	}
	host.hears = free.LocalAddr().String()
	free.Close()
	a.hails = []string{host.hears}
	host.allowJoining(false)
	if got := a.findThumpers(); len(got) != 0 {
		t.Error("a closed Thumper answered:", got)
	}
	if err := host.allowJoining(true); err != nil {
		t.Fatal(err)
	}
	got := a.findThumpers()
	if len(got) != 1 || got[0].Address != addr || got[0].Name != "snadworm"+host.network().ID {
		t.Error("found", got)
	}
	host.allowJoining(false)
}

func TestDailyCopies(t *testing.T) {
	store, _ := openStore(t.TempDir(), "x")
	dir := filepath.Join(filepath.Dir(store.path), "backups")
	os.MkdirAll(dir, 0o700)
	for _, day := range []string{"01", "02", "03", "04", "05", "06", "07", "08"} {
		os.WriteFile(filepath.Join(dir, "settings-2020-01-"+day+".json"), nil, 0o600)
	}
	store.change(func(s *Settings) error { s.Name = "new-name"; return nil })
	store.change(func(s *Settings) error { s.Name = "newer-name"; return nil })
	all, _ := filepath.Glob(filepath.Join(dir, "settings-*.json"))
	old, _ := os.ReadFile(all[len(all)-1])
	if len(all) != 7 || !strings.Contains(string(old), `"name": "x"`) {
		t.Error(all, string(old))
	}
}

// A Thumper behind a public name, such as one from Tailscale Funnel, only gets connections that say which name they want.
func TestReachByName(t *testing.T) {
	for addr, good := range map[string]bool{"pc.tail1234.ts.net:443": true, "192.168.1.2:47800": true, "nonsense": false, "a b.net:1": false, "pc.net:0": false, "pc.net:99999": false} {
		if goodReach([]string{addr}) != good {
			t.Error(addr)
		}
	}
	w, _ := startWorm(t, "alpha")
	l, _ := net.Listen("tcp4", "127.0.0.1:0")
	defer l.Close()
	name := make(chan string, 1)
	go func() {
		c, err := l.Accept()
		if err != nil {
			return
		}
		defer c.Close()
		hello := make([]byte, 4096)
		n, _ := c.Read(hello)
		name <- string(hello[:n])
	}()
	_, port, _ := net.SplitHostPort(l.Addr().String())
	ctx, cancel := context.WithTimeout(t.Context(), 2*time.Second)
	defer cancel()
	w.reach(ctx, "localhost:"+port, "")
	if !strings.Contains(<-name, "localhost") {
		t.Error("the connection does not say where it wants to go")
	}
}

func TestPodmanIsCareful(t *testing.T) {
	w, _ := startWorm(t, "alpha")
	w.podman = []string{"never-runs"}
	for _, c := range []Container{{Name: "--privileged", Image: "x"}, {Name: "a", Image: "--volume=/:/x"}, {Name: "a", Image: "x", Port: pagePort, Inside: 80}, {Name: "a b", Image: "x"}} {
		if _, err := w.containers(t.Context(), "add", c); err == nil || strings.Contains(err.Error(), "never-runs") {
			t.Errorf("%+v reached podman: %v", c, err)
		}
	}
	list, err := readContainers(`[{"Names":["web"],"Image":"nginx","State":"running","Status":"Up","Ports":[{"host_ip":"127.0.0.1","container_port":80,"host_port":8080}]},{"Names":["db"],"Ports":null}]`)
	if err != nil || len(list) != 2 || list[0].Port != 8080 || list[1].Name != "db" {
		t.Error(list, err)
	}
}

func TestPodmanComplaints(t *testing.T) {
	bad := readComplaints("w\x00s\x00l\x00: Unknown key\ntime=1 level=warning msg=a\nError: no such image\ntime=2 level=error msg=b\n")
	if strings.Contains(bad, "Unknown key") || mainComplaint(bad) != "Error: no such image" {
		t.Fatalf("%q", bad)
	}
	if got := mainComplaint("only this"); got != "only this" {
		t.Fatal(got)
	}
}

func TestSetPort(t *testing.T) {
	host, addr := thumper(t)
	ip, _, _ := net.SplitHostPort(addr)
	fl, err := net.Listen("tcp", ":0")
	if err != nil {
		t.Fatal(err)
	}
	_, freeStr, _ := net.SplitHostPort(fl.Addr().String())
	fl.Close()
	free, _ := strconv.Atoi(freeStr)

	if err := host.setPort(free); err != nil {
		t.Fatal(err)
	}
	s := host.store.get()
	if s.Port != free {
		t.Fatalf("port not saved: %d", s.Port)
	}
	want := net.JoinHostPort(ip, freeStr)
	if len(s.Reach) == 0 || s.Reach[0] != want {
		t.Fatalf("reach not moved to the new port: %v", s.Reach)
	}
	if m, _ := s.Network.find(host.key); len(m.Addrs) == 0 || m.Addrs[0] != want {
		t.Fatalf("the Thumper address others use was not updated: %v", m.Addrs)
	}
	for _, bad := range []int{0, 70000, pagePort, proxyPort} {
		if host.setPort(bad) == nil {
			t.Errorf("accepted a port it should refuse: %d", bad)
		}
	}
	busy, err := net.Listen("tcp", ":0")
	if err != nil {
		t.Fatal(err)
	}
	defer busy.Close()
	_, busyStr, _ := net.SplitHostPort(busy.Addr().String())
	taken, _ := strconv.Atoi(busyStr)
	if host.setPort(taken) == nil {
		t.Error("accepted a port already in use")
	}
}
