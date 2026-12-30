package main

import (
	"context"
	"fmt"
	"math/rand/v2"
	"slices"
	"testing"
	"time"
)

// apart is a Thumper's store without any connection, for testing what happens while Thumpers can't reach each other.
func apart(t *testing.T, name string, n *Network) *Store {
	t.Helper()
	st, err := openStore(t.TempDir(), name)
	if err != nil {
		t.Fatal(err)
	}
	if n != nil {
		st.change(func(s *Settings) error { s.Network, s.Thumper = n, true; return nil })
	}
	return st
}

func must(t *testing.T, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
}

func alter(st *Store, do func(n *Network)) error {
	return st.edit(func(s *Settings) error { do(s.Network); return nil })
}

func member(n *Network, key string) *Member {
	for i := range n.Members {
		if n.Members[i].Key == key {
			return &n.Members[i]
		}
	}
	return &Member{}
}

// appoint gives a role with the owner code.
func appoint(st *Store, code, key, role string) error {
	return st.edit(func(s *Settings) error { return s.Network.grant(code, key, role) })
}

// pair is two Thumpers that know the same devices x and y.
func pair(t *testing.T) (one, two *Store, code string) {
	one, two = apart(t, "one", nil), apart(t, "two", nil)
	code, err := one.becomeThumper(nil)
	must(t, err)
	must(t, alter(one, func(n *Network) {
		n.Members = append(n.Members, Member{Name: "two", Key: two.get().key()}, Member{Name: "x", Key: "x"}, Member{Name: "y", Key: "y"})
		n.Services = append(n.Services, Service{Name: "ai", Device: "x", Port: 1234, Allow: []string{"y"}})
	}))
	must(t, appoint(one, code, two.get().key(), "thumper"))
	must(t, two.change(func(s *Settings) error { s.Network, s.Thumper = one.get().Network, true; return nil }))
	return
}

func meet(t *testing.T, stores ...*Store) *Network {
	t.Helper()
	a, b := stores[0].get().Network, stores[1].get().Network
	one, two := merge(a, b), merge(b, a)
	if jsonOf(one) != jsonOf(two) {
		t.Fatalf("they disagree:\n%s\n%s", jsonOf(one), jsonOf(two))
	}
	if jsonOf(merge(one, a)) != jsonOf(one) || !sound(one) {
		t.Fatal("the result does not hold:", jsonOf(one))
	}
	return one
}

func TestMergeKeepsBoth(t *testing.T) {
	one, two, _ := pair(t)
	must(t, alter(one, func(n *Network) { n.Members = append(n.Members, Member{Name: "phone", Key: "p1"}) }))
	must(t, alter(two, func(n *Network) {
		n.Members = append(n.Members, Member{Name: "phone", Key: "p2"})
		n.Services = append(n.Services, Service{Name: "wiki", Device: "y", Port: 80})
	}))
	n := meet(t, one, two)
	n.distinct()
	p1, p2 := member(n, "p1").Name, member(n, "p2").Name
	if len(n.Members) != 6 || len(n.Services) != 2 || p1 == p2 || min(p1, p2) != "phone" || max(p1, p2) != "phone-2" {
		t.Error(jsonOf(n))
	}
}

func TestNewestStampWins(t *testing.T) {
	one, two, _ := pair(t)
	for i := range 5 { // many old changes must not beat one newer change
		must(t, alter(one, func(n *Network) { n.Services[0].Port = 2000 + i }))
	}
	time.Sleep(20 * time.Millisecond)
	must(t, alter(two, func(n *Network) { n.Services[0].Port = 3000 }))
	if n := meet(t, one, two); n.Services[0].Port != 3000 {
		t.Error("an older change won:", n.Services[0].Port)
	}
	// a clock that runs behind still gives a later stamp than what was known
	future := time.Now().Add(time.Hour).UnixMilli()
	must(t, one.change(func(s *Settings) error { s.Network.Services[0].V = future; return nil }))
	must(t, alter(one, func(n *Network) { n.Services[0].Port = 4000 }))
	if v := one.get().Network.Services[0].V; v <= future {
		t.Error("the stamp went back in time")
	}
}

func TestRemovalWins(t *testing.T) {
	one, two, _ := pair(t)
	must(t, alter(one, func(n *Network) { dropMember(n, "x") }))
	time.Sleep(5 * time.Millisecond)
	must(t, alter(two, func(n *Network) {
		member(n, "x").Exit = true
		n.Services = append(n.Services, Service{Name: "late", Device: "x", Port: 80}, Service{Name: "open", Device: "y", Port: 81, Allow: []string{"x"}})
	}))
	n := meet(t, one, two)
	if _, ok := n.find("x"); ok || len(n.Services) != 1 || n.Services[0].Name != "open" {
		t.Error("a removed device is back:", jsonOf(n))
	}
	// joining again counts, whoever still has the old list
	must(t, alter(one, func(n *Network) { n.Members = append(n.Members, Member{Name: "x", Key: "x"}) }))
	if _, ok := meet(t, one, two).find("x"); !ok {
		t.Error("joining again did not work")
	}
	// the same for a service
	must(t, alter(one, func(n *Network) { n.Services = append(n.Services, Service{Name: "ai", Device: "y", Port: 82}) }))
	if s, ok := meet(t, one, two).service("ai"); !ok || s.Port != 82 {
		t.Error("a service could not be made again:", s)
	}
}

func TestLostRoleLosesItsChanges(t *testing.T) {
	one, two, code := pair(t)
	key := two.get().key()
	must(t, alter(two, func(n *Network) { n.Members = append(n.Members, Member{Name: "early", Key: "early"}) }))
	must(t, one.change(func(s *Settings) error { s.Network = merge(s.Network, two.get().Network); return nil }))
	must(t, appoint(one, code, key, ""))
	time.Sleep(5 * time.Millisecond)
	must(t, alter(two, func(n *Network) {
		n.Members = append(n.Members, Member{Name: "sneaky", Key: "sneaky"})
		member(n, "y").Exit = true
		member(n, key).Exit = true
	}))
	n := meet(t, one, two)
	if _, ok := n.find("sneaky"); ok {
		t.Error("a device let in without the role stays")
	}
	if _, ok := n.find("early"); !ok {
		t.Error("a device let in while it was still a Thumper is gone")
	}
	if m := member(n, key); m.Key == "" || m.leads() || member(n, "y").Key == "" || member(n, "y").Exit {
		t.Error(jsonOf(n))
	}
}

// Three Thumpers change things at random and also remove, let in and demote each other's devices. They must all end up the same.
func TestAlwaysAgree(t *testing.T) {
	for round := range 15 {
		one, two, code := pair(t)
		three := apart(t, "three", nil)
		must(t, alter(one, func(n *Network) {
			n.Members = append(n.Members, Member{Name: "three", Key: three.get().key()})
		}))
		must(t, appoint(one, code, three.get().key(), "thumper"))
		stores := []*Store{one, two, three}
		keys := []string{one.get().key(), two.get().key(), three.get().key()}
		start := one.get().Network
		for _, st := range stores {
			must(t, st.change(func(s *Settings) error { s.Network, s.Thumper = merge(start, start), true; return nil }))
		}
		for step := range 25 {
			st := stores[rand.IntN(3)]
			key, own := fmt.Sprint("d", rand.IntN(4)), st.get().key()
			if st.get().Network.Roles[own].Role == "" {
				continue // it knows that it lost its role
			}
			must(t, alter(st, func(n *Network) {
				switch _, in := n.find(key); rand.IntN(6) {
				case 5:
					if other := keys[rand.IntN(3)]; other != own {
						role := "thumper"
						if n.Roles[other].Role != "" {
							role = ""
						}
						must(t, n.grant(code, other, role))
					}
				case 0:
					dropMember(n, key)
				case 1:
					if !in {
						n.Members = append(n.Members, Member{Name: fmt.Sprint("new", step), Key: key})
					}
				case 2:
					member(n, key).Filter = step%2 == 0
				case 3:
					n.Services = slices.DeleteFunc(n.Services, func(s Service) bool { return s.Name == "ai" })
				case 4:
					if in {
						n.Services = append(slices.DeleteFunc(n.Services, func(s Service) bool { return s.Name == key }), Service{Name: key, Device: key, Port: 100 + step})
					}
				}
			}))
			if rand.IntN(3) == 0 {
				other := stores[rand.IntN(3)].get().Network
				must(t, st.change(func(s *Settings) error { s.Network = merge(s.Network, other); return nil }))
			}
		}
		lists := []*Network{one.get().Network, two.get().Network, three.get().Network}
		pairs := [][2]int{{0, 1}, {0, 2}, {1, 2}, {1, 0}, {2, 0}, {2, 1}}
		for turn := 0; ; turn++ { // each tells the others in any order, until nobody hears anything new
			news := false
			rand.Shuffle(len(pairs), func(i, j int) { pairs[i], pairs[j] = pairs[j], pairs[i] })
			for _, p := range pairs {
				next := merge(lists[p[0]], lists[p[1]])
				news = news || jsonOf(next) != jsonOf(lists[p[0]])
				lists[p[0]] = next
			}
			if !news {
				break
			}
			if turn > 5 {
				t.Fatal("they never stop talking")
			}
		}
		for _, n := range lists {
			if jsonOf(n) != jsonOf(lists[0]) || !sound(n) {
				t.Fatalf("round %d: they disagree:\n%s\n%s", round, jsonOf(lists[0]), jsonOf(n))
			}
			for key := range n.Gone {
				if m, ok := n.find(key); ok && n.left(key, m.Joined) {
					t.Fatal("a removed device is back:", key)
				}
			}
			for _, s := range n.Services {
				if n.dropped(s) {
					t.Fatal("a service of a removed device is back:", s.Name)
				}
			}
		}
	}
}

// A stolen Thumper has its own key and the whole list, but not the owner code.
func TestStolenThumper(t *testing.T) {
	one, two, code := pair(t)
	own, thief := one.get().key(), two.get().key()
	if appoint(two, "AAAA-BBBB", "x", "thumper") == nil || appoint(two, newCode(), own, "") == nil {
		t.Error("a role was given or taken without the owner code")
	}
	// tamper changes the thief's list behind Burrow's back, and gives what an honest Thumper makes of it
	tamper := func(do func(n *Network)) *Network {
		bad := two.get().Network
		do(bad)
		return merge(one.get().Network, bad)
	}
	was := jsonOf(one.get().Network)
	later := time.Now().Add(time.Hour).UnixMilli()
	for what, do := range map[string]func(n *Network){
		"changed a device":           func(n *Network) { member(n, "y").Name = "evil" },
		"changed with a newer stamp": func(n *Network) { member(n, "y").Exit = true; member(n, "y").V = later },
		"changed a service":          func(n *Network) { n.Services[0].Port = 6666; n.Services[0].V = later },
		"called itself the one":      func(n *Network) { member(n, "x").Thumper = true },
		"made up a role": func(n *Network) {
			n.Roles["x"] = Grant{Role: "thumper", Since: later, V: later, Sig: n.Roles[thief].Sig}
		},
		"moved a role":            func(n *Network) { n.Roles["x"] = n.Roles[thief] },
		"took a role":             func(n *Network) { n.Roles[own] = Grant{V: later} },
		"removed without signing": func(n *Network) { n.Gone = map[string]Mark{"y": {V: later, By: own, Term: n.Roles[own].Since}} },
		"added without signing": func(n *Network) {
			n.Members = append(n.Members, Member{Name: "spy", Key: "spy", Joined: later, Mark: Mark{V: later, By: own}})
		},
	} {
		if got := jsonOf(tamper(do)); got != was {
			t.Errorf("%s, and it was believed:\n%s", what, got)
		}
	}
	// even properly signed, it can't remove another Thumper
	must(t, alter(two, func(n *Network) { dropMember(n, own) }))
	if m := member(merge(one.get().Network, two.get().Network), own); !m.Thumper {
		t.Error("a stolen Thumper removed the honest one")
	}
	// a list from another network does not fit, not even with the same number
	other := apart(t, "other", nil)
	_, err := other.becomeThumper(nil)
	must(t, err)
	foreign := other.get().Network
	foreign.Owner, foreign.ID = one.get().Network.Owner, one.get().Network.ID
	if got := jsonOf(merge(one.get().Network, foreign)); got != was {
		t.Error("believed another network:", got)
	}
	// once its role is gone, nothing it does counts any more
	must(t, one.edit(func(s *Settings) error {
		if err := s.Network.grant(code, thief, ""); err != nil {
			return err
		}
		dropMember(s.Network, thief)
		return nil
	}))
	was = jsonOf(one.get().Network)
	two.edit(func(s *Settings) error {
		s.Network.Members = append(s.Network.Members, Member{Name: "spy", Key: "spy"})
		dropMember(s.Network, "y")
		return nil
	})
	if got := jsonOf(merge(one.get().Network, two.get().Network)); got != was {
		t.Error("a removed Thumper still changes things:", got)
	}
}

// ---------- with real connections ----------

// stoppable is a Burrow that can die and come back at the same address.
func dies(t *testing.T, w *Worm) {
	t.Helper()
	w.mu.Lock()
	for _, c := range w.stays {
		c.Close()
	}
	for _, c := range w.lines {
		c.Close()
	}
	w.mu.Unlock()
}

func TestTwoThumpers(t *testing.T) {
	host, addr := thumper(t)
	b, bAddr := startWorm(t, "second")
	x, _ := startWorm(t, "x")
	y, _ := startWorm(t, "y")
	bring(t, host, addr, b)
	bring(t, host, addr, x)
	if x.setRole(b.key, "thumper", ownerOf(host)) == nil {
		t.Error("an ordinary device gave out a role")
	}
	must(t, host.setRole(b.key, "thumper", ownerOf(host)))
	eventually(t, "second is a Thumper", func() bool { return b.store.get().Thumper })
	eventually(t, "x is connected to both", func() bool { x.mu.Lock(); defer x.mu.Unlock(); return len(x.lines) == 2 })

	// a device can join through either one, and both can change things
	must(t, b.allowJoining(true))
	bring(t, b, bAddr, y)
	eventually(t, "the first one hears of y", func() bool { return online(host, y.key) })
	must(t, b.setService(Service{Name: "ai", Device: y.key, Port: 1234}, false))
	eventually(t, "the first one hears of the service", func() bool { return isService(host.store.get().Network, "ai") })

	// the first one leaves for good: the network goes on
	must(t, host.leave())
	eventually(t, "it is gone from the list", func() bool { _, ok := x.network().find(host.key); return !ok && x.network() != nil })
	eventually(t, "x sees y through the second", func() bool { return online(x, y.key) })
	if got, err := say(x, y.key, "spice"); err != nil || got != "x asks y for tea: spice" {
		t.Error(got, err)
	}
	if b.store.get().Network == nil || !b.store.get().Thumper || host.store.get().Network != nil {
		t.Error("the wrong one left")
	}
}

func TestRelayThroughTheOther(t *testing.T) {
	host, addr := thumper(t)
	b, _ := startWorm(t, "second")
	x, _ := startWorm(t, "x")
	y, _ := startWorm(t, "y")
	for _, w := range []*Worm{b, x, y} {
		bring(t, host, addr, w)
	}
	must(t, host.setRole(b.key, "thumper", ownerOf(host)))
	eventually(t, "y is connected to both", func() bool { y.mu.Lock(); defer y.mu.Unlock(); return len(y.lines) == 2 })
	eventually(t, "x is connected to both", func() bool { x.mu.Lock(); defer x.mu.Unlock(); return len(x.lines) == 2 })
	// y loses the first one, and nobody can be reached directly
	host.mu.Lock()
	host.stays[y.key].Close()
	host.mu.Unlock()
	x.mu.Lock()
	for _, seen := range x.seen {
		seen[y.key] = nil
	}
	x.mu.Unlock()
	c, err := x.ask(context.Background(), y.key)
	if err != nil {
		t.Fatal("not relayed by the second one:", err)
	}
	c.Close()
}

func TestBackupTakesOver(t *testing.T) {
	host, addr := thumper(t)
	b, _ := startWorm(t, "backup")
	x, _ := startWorm(t, "x")
	bring(t, host, addr, b)
	bring(t, host, addr, x)
	if b.takeOver() == nil || x.takeOver() == nil {
		t.Error("took over without being approved")
	}
	must(t, host.setRole(b.key, "backup", ownerOf(host)))
	eventually(t, "it knows", func() bool { m, _ := b.store.get().Network.find(b.key); return m.Backup })
	eventually(t, "x knows where to find it", func() bool { m, _ := x.store.get().Network.find(b.key); return m.Backup && len(m.Addrs) == 1 })
	if b.takeOver() == nil {
		t.Error("took over while the Thumper runs")
	}

	// the Thumper dies
	was := host.store.get()
	must(t, host.store.change(func(s *Settings) error { s.forget(); return nil }))
	dies(t, host)
	eventually(t, "the backup is alone", func() bool { b.mu.Lock(); defer b.mu.Unlock(); return len(b.lines) == 0 })
	time.Sleep(200 * time.Millisecond)
	if b.store.get().Thumper {
		t.Error("took over without asking")
	}
	must(t, b.takeOver())
	for range 4 { // x looks for it at most every ten seconds
		if online(x, x.key) {
			break
		}
		time.Sleep(3 * time.Second)
	}
	eventually(t, "x found the new Thumper", func() bool { return online(x, x.key) && online(b, x.key) })
	must(t, b.remove(x.key, ""))
	eventually(t, "x is out", func() bool { return x.store.get().Network == nil })

	// the old one returns with its old list, which must not bring x back
	must(t, host.store.change(func(s *Settings) error { *s = was; return nil }))
	host.nudge()
	eventually(t, "the old one learned what happened", func() bool {
		n := host.store.get().Network
		_, in := n.find(x.key)
		m, _ := n.find(b.key)
		return !in && m.Thumper
	})
	if _, in := b.store.get().Network.find(x.key); in {
		t.Error("the old list brought x back")
	}
	must(t, host.setRole(b.key, "backup", ""))
	eventually(t, "it goes back to being a backup", func() bool { s := b.store.get(); m, _ := s.Network.find(b.key); return !s.Thumper && m.Backup })
}

// A backup signs its own goodbye. When it joins again it is an ordinary device, which needs no code to remove.
func TestBackupLeavesAndReturns(t *testing.T) {
	host, addr := thumper(t)
	b, _ := startWorm(t, "backup")
	bring(t, host, addr, b)
	must(t, host.setRole(b.key, "backup", ownerOf(host)))
	eventually(t, "it knows", func() bool { m, _ := b.store.get().Network.find(b.key); return m.Backup })
	if host.remove(b.key, "") == nil || host.remove(b.key, newCode()) == nil {
		t.Error("removed a backup without the owner code")
	}
	must(t, b.leave())
	eventually(t, "it is off the list", func() bool { _, in := host.store.get().Network.find(b.key); return !in })
	must(t, host.allowJoining(true))
	bring(t, host, addr, b)
	if m, in := host.store.get().Network.find(b.key); !in || m.leads() {
		t.Error("it did not come back as an ordinary device")
	}
	must(t, host.remove(b.key, ""))
	eventually(t, "it is out", func() bool { return b.store.get().Network == nil })
	// a Thumper goes with the code
	must(t, host.allowJoining(true))
	bring(t, host, addr, b)
	must(t, host.setRole(b.key, "thumper", ownerOf(host)))
	eventually(t, "it runs", func() bool { return b.store.get().Thumper })
	must(t, host.remove(b.key, ownerOf(host)))
	eventually(t, "it is out again", func() bool { return b.store.get().Network == nil && !b.store.get().Thumper })
}

func TestPageRoles(t *testing.T) {
	host, addr := thumper(t)
	b, _ := startWorm(t, "backup")
	bring(t, host, addr, b)
	_, h := openPage(t, host)
	_, o := openPage(t, b)
	for _, path := range []string{"/role", "/takeover"} {
		if code, _ := h.call(path, `{}`, nil); code != 401 {
			t.Errorf("%s without signing in gave %d", path, code)
		}
	}
	h.signIn()
	o.signIn()
	if code, _ := h.call("/role", `{"key":"`+b.key+`","role":"emperor"}`, nil); code != 400 {
		t.Error("an unknown role gave", code)
	}
	if code, _ := h.call("/role", `{"key":"`+b.key+`","role":"backup"}`, nil); code != 400 {
		t.Error("a role without the owner code gave", code)
	}
	h.must("/role", `{"key":"`+b.key+`","role":"backup","owner":"`+ownerOf(host)+`"}`)
	eventually(t, "the backup knows", func() bool { m, _ := b.store.get().Network.find(b.key); return m.Backup })
	if o.must("/state", `{}`)["takeover"] != false {
		t.Error("asked to take over while the Thumper runs")
	}
	must(t, host.store.change(func(s *Settings) error { s.forget(); return nil }))
	dies(t, host)
	eventually(t, "the question", func() bool { return o.must("/state", `{}`)["takeover"] == true })
	o.must("/takeover", `{}`)
	if s := o.must("/state", `{}`); s["thumper"] != true || s["takeover"] != false {
		t.Error("after taking over:", s["thumper"], s["takeover"])
	}
}
