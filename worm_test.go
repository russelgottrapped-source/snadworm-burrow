package main

import (
	"bytes"
	"context"
	"io"
	"net"
	"sync"
	"testing"
	"time"
)

// startWorm runs a Burrow that only this machine can reach, and greets whoever connects.
func startWorm(t *testing.T, name string) (*Worm, string) {
	t.Helper()
	store, err := openStore(t.TempDir(), name)
	if err != nil {
		t.Fatal(err)
	}
	l, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	w, err := newWorm(store, l.Addr().(*net.TCPAddr).Port)
	if err != nil {
		t.Fatal(err)
	}
	w.here = func() []string { return []string{l.Addr().String()} }
	w.handle = func(c net.Conn, from Member, service string) {
		c.Write([]byte(from.Name + " asks " + store.get().Name + " for " + service + ": "))
		io.Copy(c, c)
	}
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(func() {
		cancel()
		l.Close()
		store.mu.Lock() // kept, so nothing is saved any more while the test folder is removed
	})
	go w.serve(l)
	go w.keepInTouch(ctx)
	return w, l.Addr().String()
}

func eventually(t *testing.T, what string, check func() bool) {
	t.Helper()
	for range 500 {
		if check() {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatal("never happened: " + what)
}

var owners sync.Map

func ownerOf(w *Worm) string { code, _ := owners.Load(w.key); return code.(string) }

func thumper(t *testing.T) (*Worm, string) {
	w, addr := startWorm(t, "thumper")
	code, err := w.store.becomeThumper([]string{addr})
	if err != nil {
		t.Fatal(err)
	}
	owners.Store(w.key, code)
	if err := w.allowJoining(true); err != nil {
		t.Fatal(err)
	}
	return w, addr
}

func online(w *Worm, key string) bool { m, _ := w.network().find(key); return m.Online }

func bring(t *testing.T, host *Worm, addr string, w *Worm) {
	t.Helper()
	if err := w.join(context.Background(), addr); err != nil {
		t.Fatal(err)
	}
	eventually(t, "a code on the Thumper", func() bool { return host.waiting() != nil })
	mine, theirs := w.waiting(), host.waiting()
	if mine == nil || mine.Code != theirs.Code {
		t.Fatalf("the codes differ: %+v %+v", mine, theirs)
	}
	if err := w.decide(mine.Code, true); err != nil {
		t.Fatal(err)
	}
	if err := host.decide(theirs.Code, true); err != nil {
		t.Fatal(err)
	}
	eventually(t, w.store.get().Name+" online", func() bool { return online(w, w.key) })
}

func say(w *Worm, key, text string) (string, error) {
	c, err := w.dial(context.Background(), key, "tea")
	if err != nil {
		return "", err
	}
	defer c.Close()
	c.SetDeadline(time.Now().Add(5 * time.Second))
	go func() {
		c.Write([]byte(text))
		c.(interface{ CloseWrite() error }).CloseWrite()
	}()
	out, err := io.ReadAll(c)
	return string(out), err
}

func TestNetwork(t *testing.T) {
	host, addr := thumper(t)
	a, _ := startWorm(t, "alpha")
	b, _ := startWorm(t, "beta")
	bring(t, host, addr, a)
	bring(t, host, addr, b)
	eventually(t, "alpha sees beta", func() bool { return online(a, b.key) })

	expect := func(from, to *Worm, want string) {
		t.Helper()
		if got, err := say(from, to.key, "spice"); err != nil || got != want {
			t.Errorf("got %q %v, want %q", got, err, want)
		}
	}
	expect(a, b, "alpha asks beta for tea: spice") // directly
	expect(a, host, "alpha asks thumper for tea: spice")
	expect(host, a, "thumper asks alpha for tea: spice")

	// now nobody can be reached directly, so the Thumper has to pass everything on
	host.mu.Lock()
	clear(host.addrs)
	host.mu.Unlock()
	host.broadcast()
	eventually(t, "alpha forgets the direct way", func() bool { m, _ := a.network().find(b.key); return len(m.Addrs) == 0 })
	eventually(t, "beta forgets the direct way", func() bool { m, _ := b.network().find(a.key); return len(m.Addrs) == 0 })
	expect(a, b, "alpha asks beta for tea: spice")
	expect(host, b, "thumper asks beta for tea: spice")
	big := string(bytes.Repeat([]byte("melange "), 500_000))
	if got, err := say(a, b.key, big); err != nil || got != "alpha asks beta for tea: "+big {
		t.Errorf("4 MB came back as %d bytes, %v", len(got), err)
	}
	var many sync.WaitGroup
	for range 30 {
		many.Go(func() { expect(b, a, "beta asks alpha for tea: spice") })
	}
	many.Wait()

	// removing beta cuts what it has open, and it can't come back
	line, err := b.dial(context.Background(), a.key, "tea")
	if err != nil {
		t.Fatal(err)
	}
	if err := host.remove(b.key, ""); err != nil {
		t.Fatal(err)
	}
	line.SetReadDeadline(time.Now().Add(5 * time.Second))
	if _, err := io.ReadAll(line); err != nil {
		if ne, ok := err.(net.Error); ok && ne.Timeout() {
			t.Error("a removed device keeps its open connection")
		}
	}
	eventually(t, "beta forgets the network", func() bool { return b.store.get().Network == nil })
	eventually(t, "alpha forgets beta", func() bool { _, ok := a.network().find(b.key); return !ok })
	b.store.change(func(s *Settings) error { s.Network, s.Via = host.store.get().Network, addr; return nil })
	if _, err := b.ask(context.Background(), a.key); err == nil {
		t.Error("a removed device could still call")
	}
	if a.remove(host.key, "") == nil {
		t.Error("an ordinary device removed another one")
	}
}

func TestThumperComesBack(t *testing.T) {
	host, addr := thumper(t)
	a, _ := startWorm(t, "alpha")
	bring(t, host, addr, a)
	host.mu.Lock()
	host.stays[a.key].Close()
	host.mu.Unlock()
	eventually(t, "alpha notices", func() bool { return !online(a, a.key) })
	eventually(t, "alpha returns by itself", func() bool { return online(a, a.key) && online(host, a.key) })
}

func TestJoining(t *testing.T) {
	host, addr := thumper(t)
	a, _ := startWorm(t, "alpha")
	ctx := context.Background()

	host.allowJoining(false)
	if a.join(ctx, addr) == nil {
		t.Error("joined while connection mode was off")
	}
	host.allowJoining(true)

	// a refusal on either screen clears both, so the next try is never blocked by an old one
	for _, refuser := range []*Worm{a, host} {
		if err := a.join(ctx, addr); err != nil {
			t.Fatal(err)
		}
		eventually(t, "both codes", func() bool { return host.waiting() != nil && a.waiting() != nil })
		if refuser.decide("000 00x", true) == nil {
			t.Error("a wrong code was accepted")
		}
		refuser.decide(refuser.waiting().Code, false)
		eventually(t, "both screens clear", func() bool { return host.waiting() == nil && a.waiting() == nil })
	}

	// one yes is not enough
	if err := a.join(ctx, addr); err != nil {
		t.Fatal(err)
	}
	eventually(t, "a code on the Thumper", func() bool { return host.waiting() != nil })
	host.decide(host.waiting().Code, true)
	time.Sleep(100 * time.Millisecond)
	if len(host.network().Members) != 1 || a.network() != nil {
		t.Error("joined with only one yes")
	}
	other, _ := startWorm(t, "beta")
	if other.join(ctx, addr) == nil {
		t.Error("a second device pushed in while a code was on screen")
	}
	a.decide(a.waiting().Code, true)
	eventually(t, "alpha is in", func() bool { return a.network() != nil })

	twin, _ := startWorm(t, "alpha")
	if twin.join(ctx, addr) == nil {
		t.Error("two devices got the same name")
	}
}

// Somebody in the middle pretends to be the Thumper to the device, and the device to the Thumper.
func TestManInTheMiddle(t *testing.T) {
	host, addr := thumper(t)
	a, _ := startWorm(t, "alpha")
	fake, fakeAddr := thumper(t)
	fake.store.change(func(s *Settings) error { s.Network.ID = host.store.get().Network.ID; return nil })
	evil, _ := startWorm(t, "alpha")
	if err := a.join(context.Background(), fakeAddr); err != nil {
		t.Fatal(err)
	}
	if err := evil.join(context.Background(), addr); err != nil {
		t.Fatal(err)
	}
	eventually(t, "a code on the Thumper", func() bool { return host.waiting() != nil })
	if a.waiting().Code == host.waiting().Code {
		t.Error("both screens show the same code with somebody in between")
	}
}

func TestBrokenPromise(t *testing.T) {
	host, addr := thumper(t)
	a, _ := startWorm(t, "alpha")
	c, err := a.reach(context.Background(), addr, "")
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	send(c, msg{Type: "join", Name: "alpha", Commit: a.me().promise()})
	if m, err := receive(c, small); err != nil || m.Type != "nonce" {
		t.Fatal(m, err)
	}
	send(c, msg{Type: "nonce", Nonce: make([]byte, 32)}) // not the number that was promised
	c.SetReadDeadline(time.Now().Add(3 * time.Second))
	if _, err := receive(c, small); err == nil || host.waiting() != nil {
		t.Error("a changed number was accepted")
	}
}

func TestStrangers(t *testing.T) {
	host, addr := thumper(t)
	a, _ := startWorm(t, "alpha")
	bring(t, host, addr, a)
	x, _ := startWorm(t, "stranger")
	for _, m := range []msg{{Type: "stay"}, {Type: "call", To: a.key}, {Type: "direct", Name: "tea"}, {Type: "answer", ID: "x"}} {
		c, err := x.reach(context.Background(), addr, host.key)
		if err != nil {
			t.Fatal(err)
		}
		send(c, m)
		c.SetReadDeadline(time.Now().Add(3 * time.Second))
		if got, err := receive(c, large); err != nil || got.Type != "no" || got.Network != nil {
			t.Errorf("a stranger's %q got %+v %v", m.Type, got, err)
		}
		c.Close()
	}
	// another device behind the Thumper's address is noticed before anything is sent
	if _, err := a.reach(context.Background(), addr, x.key); err == nil {
		t.Error("connected to a device with the wrong key")
	}
	// a huge message is refused without reading it
	c, err := x.reach(context.Background(), addr, "")
	if err != nil {
		t.Fatal(err)
	}
	c.Write([]byte{0xff, 0xff, 0xff, 0xff})
	c.SetReadDeadline(time.Now().Add(3 * time.Second))
	if _, err := receive(c, small); err == nil {
		t.Error("a huge message got an answer")
	}
}

func TestSettingsSurvive(t *testing.T) {
	dir := t.TempDir()
	one, err := openStore(dir, "KARL_VALPO")
	if err != nil || one.get().Name != "karl-valpo" {
		t.Fatal(err)
	}
	if _, err := one.becomeThumper(nil); err != nil {
		t.Fatal(err)
	}
	if err := one.change(func(s *Settings) error { s.Network = nil; return Problem("no") }); err == nil || one.get().Network == nil {
		t.Error("a refused change must leave the settings alone")
	}
	two, err := openStore(dir, "other")
	if err != nil || two.get().key() != one.get().key() || two.get().Network.ID != one.get().Network.ID {
		t.Error("settings did not survive a restart")
	}
}
