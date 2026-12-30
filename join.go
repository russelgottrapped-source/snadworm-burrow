package main

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"net"
	"net/netip"
	"slices"
	"time"
)

const (
	joinFor = 10 * time.Minute // connection mode ends by itself
	codeFor = 2 * time.Minute
)

// Pending is a device joining, until both owners have compared the code on their screens.
type Pending struct {
	Name string `json:"name"` // the other side
	Code string `json:"code"`
	Mine bool   `json:"mine"` // the owner here said yes
	Link bool   `json:"link"` // two networks linking, not a device joining

	conn   net.Conn
	theirs bool
	host   bool     // this side is the Thumper
	key    string   // the other side's key
	addr   string   // where the Thumper answered
	reach  []string // where a linking Thumper can be found
	days   int      // how long a guest may stay, or 0 for good
}

func digest(parts ...[]byte) []byte {
	h := sha256.New()
	for _, p := range parts { // the length in front keeps two parts from being read as one
		h.Write(binary.BigEndian.AppendUint32(nil, uint32(len(p))))
		h.Write(p)
	}
	return h.Sum(nil)
}

type side struct {
	name, key string
	nonce     []byte
}

func (s side) promise() []byte {
	return digest([]byte("burrow promise"), []byte(s.name), []byte(s.key), s.nonce)
}

// matchingCode is the same on both screens only if nobody in between swapped a key.
func matchingCode(network string, device, thumper side) string {
	sum := digest([]byte("burrow code"), []byte(network), []byte(device.name), []byte(device.key), device.nonce,
		[]byte(thumper.name), []byte(thumper.key), thumper.nonce)
	n := binary.BigEndian.Uint64(sum) % 1_000_000
	return fmt.Sprintf("%03d %03d", n/1000, n%1000)
}

func (w *Worm) me() side {
	nonce := make([]byte, 32)
	rand.Read(nonce)
	return side{w.store.get().Name, w.key, nonce}
}

// allowJoining turns connection mode on or off. Without it, a Thumper ignores devices it does not know.
func (w *Worm) allowJoining(yes bool) error {
	if !w.store.get().Thumper {
		return Problem("No thumper planted here. Make this device a Thumper first.")
	}
	w.mu.Lock()
	defer w.mu.Unlock()
	w.joinUntil = time.Time{}
	if w.hailing != nil {
		w.hailing.Close()
		w.hailing = nil
	}
	if yes {
		w.joinUntil = time.Now().Add(joinFor)
		if w.hears != "" {
			if u, err := net.ListenPacket("udp4", w.hears); err == nil { // without it, typing the address still works
				w.hailing = u
				time.AfterFunc(joinFor, func() { u.Close() })
				go w.answerHails(u)
			} else {
				fmt.Printf("Other devices can't find this Thumper by looking, so type its address there. Details: %v\n", err)
			}
		}
	}
	return nil
}

func (w *Worm) waiting() *Pending {
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.pending == nil {
		return nil
	}
	p := *w.pending
	return &p
}

// propose shows the code to the owner. Only one at a time, so nobody can keep trying until a code matches.
func (w *Worm) propose(p *Pending) bool {
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.pending != nil {
		return false
	}
	w.pending = p
	p.conn.SetDeadline(time.Now().Add(codeFor))
	go w.watch(p)
	return true
}

// join asks a Thumper to let this device in. This side promises its random number first and shows it only after the
// Thumper's, so neither can choose numbers until the code happens to match.
func (w *Worm) join(ctx context.Context, addr string) error { return w.knock(ctx, addr, "join") }

// link asks the Thumper of another network to link the two, with the same code on both screens.
func (w *Worm) link(ctx context.Context, addr string) error { return w.knock(ctx, addr, "link") }

func (w *Worm) knock(ctx context.Context, addr, kind string) error {
	s, link := w.store.get(), kind == "link"
	if !link && s.Network != nil {
		return Problem("This worm already has a network. Leave that one first.")
	}
	if link && !s.Thumper {
		return Problem("Only a Thumper calls the worms. Link networks on the Thumper.")
	}
	if w.waiting() != nil {
		return Problem("One rider at a time. Accept or refuse the other request first.")
	}
	ctx, cancel := context.WithTimeout(ctx, 8*time.Second)
	defer cancel()
	c, err := w.reach(ctx, addr, "")
	if err != nil {
		return Problem("No thumper answers there. Check the address, and that Burrow is running on the Thumper.")
	}
	c.SetDeadline(time.Now().Add(10 * time.Second))
	me := w.me()
	if link { // two networks meet, so it is the network's name that counts
		me.name = "snadworm" + s.Network.ID
	}
	send(c, msg{Type: kind, Name: me.name, Commit: me.promise(), Reach: s.Reach})
	m, err := receive(c, small)
	if err != nil || m.Type != "nonce" || len(m.Nonce) != 32 || !nameRule.MatchString(m.Name) || !idRule.MatchString(m.ID) {
		c.Close()
		switch m.Name {
		case "taken":
			return Problem(fmt.Sprintf("Another tribe already holds the name %s. Rename this device first.", me.name))
		case "busy":
			return Problem("The Thumper is busy with another rider. Try again in a moment.")
		case "own":
			return Problem("The snake bites its tail. That Thumper belongs to this network already.")
		case "closed":
			return Problem("The sietch is sealed. Turn on connection mode on the Thumper first.")
		}
		return Problem("That was no Thumper. The other device sent something Burrow can't read.")
	}
	thumper := side{m.Name, keyOf(c.ConnectionState()), m.Nonce}
	p := &Pending{Name: "snadworm" + m.ID, Code: matchingCode(m.ID, me, thumper), conn: c, key: thumper.key, addr: addr, Link: link}
	if send(c, msg{Type: "nonce", Nonce: me.nonce}) != nil || !w.propose(p) {
		c.Close()
		return Problem("The sand swallowed the call. Try again.")
	}
	return nil
}

// answerJoin is the Thumper's side of join.
func (w *Worm) answerJoin(c net.Conn, key string, m msg) {
	s := w.store.get()
	w.mu.Lock()
	closed, busy := !time.Now().Before(w.joinUntil), w.pending != nil
	w.mu.Unlock()
	refusal := ""
	switch {
	case !s.Thumper || closed:
		refusal = "closed"
	case busy:
		refusal = "busy"
	case m.Type == "link" && m.Name == "snadworm"+s.Network.ID:
		refusal = "own"
	case m.Type == "link" && zoneRule.MatchString(m.Name): // it does not become a device here, so any name will do
	case m.Type == "link" || !nameRule.MatchString(m.Name) || slices.ContainsFunc(s.Network.Members, func(o Member) bool { return o.Name == m.Name && o.Key != key }):
		refusal = "taken"
	}
	if refusal != "" {
		send(c, msg{Type: "no", Name: refusal})
		c.Close()
		return
	}
	me := w.me()
	send(c, msg{Type: "nonce", Name: me.name, ID: s.Network.ID, Nonce: me.nonce})
	shown, err := receive(c, small)
	device := side{m.Name, key, shown.Nonce}
	p := &Pending{Name: device.name, Code: matchingCode(s.Network.ID, device, me), conn: c, key: key, host: true, Link: m.Type == "link"}
	if goodReach(m.Reach) {
		p.reach = m.Reach
	}
	if err != nil || len(shown.Nonce) != 32 || subtle.ConstantTimeCompare(device.promise(), m.Commit) != 1 || !w.propose(p) {
		c.Close()
	}
}

// decide is the owner's answer. The code goes with it, so a click can't accept a request that came in a moment later.
func (w *Worm) decide(code string, yes bool) error {
	w.mu.Lock()
	p := w.pending
	if p == nil || p.Code != code {
		w.mu.Unlock()
		return Problem("The moment has passed. That request is gone, so start again.")
	}
	if !yes {
		w.pending = nil
	}
	p.Mine = yes
	w.mu.Unlock()
	if !yes {
		return p.conn.Close() // the other screen sees this and stops waiting too
	}
	if p.host {
		w.admit(p)
	} else if send(p.conn, msg{Type: "yes"}) != nil {
		return Problem("The sand swallowed the call. Start again.")
	}
	return nil
}

// admit adds the device once both owners said yes.
func (w *Worm) admit(p *Pending) {
	w.mu.Lock()
	ready := w.pending == p && p.Mine && p.theirs
	if ready {
		w.pending = nil
	}
	w.mu.Unlock()
	if !ready {
		return
	}
	defer p.conn.Close()
	if p.Link {
		if w.addLink(Link{Key: p.key, Name: p.Name, Addrs: p.reach}) == nil {
			send(p.conn, msg{Type: "welcome", Reach: w.store.get().Reach})
		}
		return
	}
	until := int64(0)
	if p.days > 0 {
		until = time.Now().AddDate(0, 0, p.days).UnixMilli()
	}
	err := w.store.edit(func(s *Settings) error {
		if s.Network == nil || !s.Thumper {
			return Problem("this network has ended")
		}
		s.Network.Members = slices.DeleteFunc(s.Network.Members, func(m Member) bool { return m.Key == p.key })
		if slices.ContainsFunc(s.Network.Members, func(m Member) bool { return m.Name == p.Name }) {
			return Problem("taken")
		}
		s.Network.Members = append(s.Network.Members, Member{Name: p.Name, Key: p.key, Until: until})
		return nil
	})
	if err == nil {
		send(p.conn, msg{Type: "welcome", Network: w.news()})
		w.broadcast()
	}
}

// watch follows the other side while a code is on screen, so both screens always agree on whether it still counts.
func (w *Worm) watch(p *Pending) {
	for {
		m, err := receive(p.conn, large)
		if err != nil {
			break
		}
		if p.host && m.Type == "yes" {
			w.mu.Lock()
			p.theirs = true
			w.mu.Unlock()
			w.admit(p)
		}
		if !p.host && m.Type == "welcome" {
			w.mu.Lock()
			mine := w.pending == p && p.Mine
			w.mu.Unlock()
			if mine && p.Link {
				l := Link{Key: p.key, Name: p.Name, Addrs: []string{p.addr}}
				for _, a := range m.Reach {
					if goodReach(m.Reach) && a != p.addr {
						l.Addrs = append(l.Addrs, a)
					}
				}
				w.addLink(l)
			} else if mine && fits(m.Network, p.key, w.key) {
				m.Network.strip()
				m.Network = merge(m.Network, m.Network) // only what is properly signed
				w.store.change(func(s *Settings) error {
					if s.Network != nil {
						return Problem("already in a network")
					}
					s.Network, s.Via = m.Network, p.addr
					return nil
				})
				w.nudge()
			}
			break
		}
	}
	p.conn.Close()
	w.mu.Lock()
	if w.pending == p {
		w.pending = nil
	}
	w.mu.Unlock()
}

// ---------- finding a Thumper on the home network ----------

const hail = "burrow: who beats here?"

// Found is a Thumper that answered. Its name proves nothing: the code on both screens does.
type Found struct {
	Name    string `json:"name"`
	Address string `json:"address"`
}

// answerHails tells devices that look for a Thumper where this one is, while connection mode is on.
func (w *Worm) answerHails(u net.PacketConn) {
	buf := make([]byte, 100)
	for {
		n, from, err := u.ReadFrom(buf)
		if err != nil {
			if isReset(err) {
				continue
			}
			return
		}
		if s := w.store.get(); string(buf[:n]) == hail && s.Thumper {
			out, _ := json.Marshal(msg{Type: "here", Name: "snadworm" + s.Network.ID, Port: w.port})
			u.WriteTo(out, from)
		}
	}
}

func (w *Worm) findThumpers() []Found {
	found := []Found{}
	u, err := net.ListenPacket("udp4", ":0")
	if err != nil {
		return found
	}
	defer u.Close()
	places := w.hails
	if places == nil {
		places = []string{fmt.Sprintf("255.255.255.255:%d", wormPort)}
		if home, err := netip.ParseAddrPort(localAddress(wormPort)); err == nil && home.Addr().Is4() { // some routers only pass this one on
			a := home.Addr().As4()
			a[3] = 255
			places = append(places, netip.AddrPortFrom(netip.AddrFrom4(a), wormPort).String())
		}
	}
	for _, place := range places {
		if to, err := net.ResolveUDPAddr("udp4", place); err == nil {
			u.WriteTo([]byte(hail), to)
		}
	}
	u.SetReadDeadline(time.Now().Add(1500 * time.Millisecond))
	buf := make([]byte, small)
	for len(found) < 20 {
		n, from, err := u.ReadFrom(buf)
		if err != nil && isReset(err) {
			continue
		}
		if err != nil {
			break
		}
		var m msg
		if json.Unmarshal(buf[:n], &m) != nil || !zoneRule.MatchString(m.Name) || m.Port < 1 || m.Port > 65535 {
			continue
		}
		f := Found{m.Name, netip.AddrPortFrom(addrOf(from), uint16(m.Port)).String()}
		if !slices.Contains(found, f) {
			found = append(found, f)
		}
	}
	return found
}
