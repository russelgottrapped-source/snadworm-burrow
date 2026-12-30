package main

import (
	"cmp"
	"crypto/ed25519"
	"crypto/hkdf"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"maps"
	"net"
	"net/netip"
	"slices"
	"strconv"
	"strings"
	"time"
)

// Several Thumpers can keep one network. Each one accepts changes on its own, also while it can't reach the others.
// When they meet they combine what they have, and keep telling each other what changed until all lists are the same:
//   - Every change has a time stamp, and the newest version of a device or service wins. A stamp is always later than
//     all stamps seen before it, so a clock that runs behind can't undo what its Thumper already knew.
//   - A removal is remembered, so an old list can't bring a device back. Only joining again with a code can.
//   - Every change is signed by the Thumper that made it. Nobody can change it afterwards, or make one in its name.
//   - Who is a Thumper or backup is signed with the owner code, which no device keeps. So a stolen Thumper can't appoint
//     or unseat anybody, and once the owner takes its role away, everything it did since then stops counting.
//
// shortcut: a stolen Thumper can still let devices in, remove ordinary ones and share services until the others hear that
// it lost its role. All Burrows need the same fields for signatures to match, so number the format before changing them.

// Mark is who changed something last, with a signature over all of it.
type Mark struct {
	V    int64  `json:"v,omitempty"` // the time stamp, in milliseconds
	By   string `json:"by,omitempty"`
	Term int64  `json:"term,omitempty"` // since when By had its role
	Sig  []byte `json:"sig,omitempty"`
}

// Grant is a role that the owner gave or, if Role is empty, took away.
type Grant struct {
	Role  string `json:"role"`
	Since int64  `json:"since"` // the start of an unbroken time as Thumper or backup
	V     int64  `json:"v"`
	Sig   []byte `json:"sig"`
}

// leads tells whether a member may keep the network: as a Thumper now, or as a backup that can take over.
func (m Member) leads() bool { return m.Thumper || m.Backup }

// signedPart leaves out what is only true at this moment, and the roles, which have their own signature.
func (m Member) signedPart() any {
	m.Online, m.Now, m.Thumper, m.Backup, m.Sig = false, nil, false, false, nil
	return m
}
func (s Service) signedPart() any { s.Sig = nil; return s }

type removal struct {
	What string
	Mark
}

func (r removal) signedPart() any { r.Sig = nil; return r }

type signable interface{ signedPart() any }

func serviceID(n string) string { return "service " + n }

func jsonOf(v any) string { data, _ := json.Marshal(v); return string(data) }

// seal is what gets signed. The owner's key is in it, so nothing can be moved to another network.
func (n *Network) seal(what signable) []byte {
	return digest([]byte(fmt.Sprintf("burrow %T", what)), []byte(n.Owner), []byte(jsonOf(what.signedPart())))
}

func (n *Network) grantSeal(key string, g Grant) []byte {
	return digest([]byte("burrow role"), []byte(n.Owner), []byte(key), []byte(jsonOf([]any{g.Role, g.Since, g.V})))
}

func verify(key string, sealed, sig []byte) bool {
	k, err := base64.StdEncoding.DecodeString(key)
	return err == nil && len(k) == ed25519.PublicKeySize && ed25519.Verify(k, sealed, sig)
}

// newCode makes a code for on paper. Its 130 random bits can't be guessed.
func newCode() string {
	raw := rand.Text()
	parts := []string{}
	for i := 0; i < len(raw); i += 4 {
		parts = append(parts, raw[i:min(i+4, len(raw))])
	}
	return strings.Join(parts, "-")
}

// readCode forgives small letters, spaces and misread characters.
func readCode(code string) string {
	return strings.Map(func(r rune) rune {
		switch {
		case r >= 'A' && r <= 'Z', r >= '2' && r <= '7':
			return r
		case r == '0': // a code never has 0, 1 or 8, so these are misread letters
			return 'O'
		case r == '1':
			return 'I'
		case r == '8':
			return 'B'
		}
		return -1
	}, strings.ToUpper(code))
}

func ownerKey(code string) (ed25519.PrivateKey, error) {
	seed, err := hkdf.Key(sha256.New, []byte(readCode(code)), nil, "burrow owner 1", ed25519.SeedSize)
	if err != nil {
		return nil, err
	}
	return ed25519.NewKeyFromSeed(seed), nil
}

// owns tells whether this is the owner code of the network.
func (n *Network) owns(code string) (ed25519.PrivateKey, error) {
	owner, err := ownerKey(code)
	if err != nil {
		return nil, err
	}
	if n == nil || keyText(owner.Public().(ed25519.PublicKey)) != n.Owner {
		return nil, Problem("The water of life rejects you. That is not the owner code of this network.")
	}
	return owner, nil
}

// grant signs a role with the owner code.
func (n *Network) grant(code, key, role string) error {
	owner, err := n.owns(code)
	if err != nil {
		return err
	}
	v := max(n.clock()+1, time.Now().UnixMilli())
	g := Grant{Role: role, Since: v, V: v}
	if old := n.Roles[key]; old.Role != "" {
		g.Since = old.Since
	}
	g.Sig = ed25519.Sign(owner, n.grantSeal(key, g))
	if n.Roles == nil {
		n.Roles = map[string]Grant{}
	}
	n.Roles[key] = g
	return nil
}

// others tells whether somebody else can keep the network going.
func (n *Network) others(me string) bool {
	return slices.ContainsFunc(n.Members, func(m Member) bool { return m.leads() && m.Key != me })
}

// clock is the latest time stamp seen so far.
func (n *Network) clock() (top int64) {
	for _, m := range n.Members {
		top = max(top, m.V, m.Joined)
	}
	for _, s := range n.Services {
		top = max(top, s.V)
	}
	for _, m := range n.Gone {
		top = max(top, m.V)
	}
	for _, g := range n.Roles {
		top = max(top, g.V)
	}
	return
}

// counts tells whether whoever made this change had the right to.
func (n *Network) counts(m Mark) bool {
	g := n.Roles[m.By]
	return g.Role != "" && g.Since == m.Term
}

func (n *Network) genuine(m Mark, what signable) bool {
	return n.counts(m) && verify(m.By, n.seal(what), m.Sig)
}

// hasRole ignores a role from before a device joined again.
func (n *Network) hasRole(key string, joined int64) bool {
	g := n.Roles[key]
	return g.Role != "" && g.V >= joined
}

// left tells whether a device that joined then was removed since. A Thumper or backup can only leave by itself:
// to remove one, the owner first takes away its role.
func (n *Network) left(key string, joined int64) bool {
	gone, ok := n.Gone[key]
	return ok && joined <= gone.V && (!n.hasRole(key, joined) || gone.By == key)
}

func (n *Network) dropped(s Service) bool {
	gone, ok := n.Gone[serviceID(s.Name)]
	return ok && s.V <= gone.V || n.left(s.Device, s.Since)
}

// newer decides between two versions of the same thing, the same way on every device.
func newer(a, b Mark, x, y any) bool {
	return a.V > b.V || a.V == b.V && jsonOf(x) > jsonOf(y)
}

// merge combines two lists of the same network, and leaves out whatever is not properly signed.
func merge(a, b *Network) *Network {
	out := &Network{ID: a.ID, Owner: a.Owner, Gone: map[string]Mark{}, Roles: map[string]Grant{}}
	both := []*Network{a, b}
	for _, n := range both {
		for key, g := range n.Roles {
			old, had := out.Roles[key]
			if (!had || g.V > old.V || g.V == old.V && jsonOf(g) > jsonOf(old)) && verify(out.Owner, out.grantSeal(key, g), g.Sig) {
				out.Roles[key] = g
			}
		}
	}
	for _, n := range both {
		for what, m := range n.Gone {
			old, had := out.Gone[what]
			if (!had || newer(m, old, m, old)) && out.genuine(m, removal{what, m}) {
				out.Gone[what] = m
			}
		}
	}
	// Only what is gone decides here, never what happens to be missing, or two Thumpers could keep disagreeing.
	members, services := map[string]Member{}, map[string]Service{}
	for _, n := range both {
		for _, m := range n.Members {
			old, had := members[m.Key]
			wins := !had || m.Joined > old.Joined || m.Joined == old.Joined && newer(m.Mark, old.Mark, m.signedPart(), old.signedPart())
			if wins && !out.left(m.Key, m.Joined) && out.genuine(m.Mark, m) {
				members[m.Key] = m
			}
		}
		for _, s := range n.Services {
			old, had := services[s.Name]
			if (!had || newer(s.Mark, old.Mark, s, old)) && !out.dropped(s) && out.genuine(s.Mark, s) {
				services[s.Name] = s
			}
		}
	}
	out.Members = slices.SortedFunc(maps.Values(members), func(x, y Member) int {
		return cmp.Or(cmp.Compare(x.Joined, y.Joined), cmp.Compare(x.Key, y.Key))
	})
	for _, name := range slices.Sorted(maps.Keys(services)) {
		out.Services = append(out.Services, services[name])
	}
	out.fillRoles()
	return out
}

// fillRoles writes the signed roles next to the devices, where the rest of Burrow looks for them.
func (n *Network) fillRoles() {
	for i := range n.Members {
		m := &n.Members[i]
		g := n.Roles[m.Key]
		if g.V < m.Joined { // from an earlier time in this network
			g = Grant{}
		}
		m.Thumper = g.Role == "thumper" || g.Role == "backup" && m.TookOver == g.V
		m.Backup = g.Role == "backup" && !m.Thumper
	}
}

// distinct shows devices with the same name apart. Two Thumpers can let those in while they can't reach each other.
func (n *Network) distinct() {
	names := map[string]bool{}
	for i := range n.Members {
		m := &n.Members[i]
		for name, k := m.Name, 2; names[m.Name]; k++ {
			m.Name = fmt.Sprintf("%s-%d", name[:min(len(name), 38)], k)
		}
		names[m.Name] = true
	}
}

// edit is change for a Thumper's list: it also stamps and signs what changed, and notes what is gone.
func (st *Store) edit(do func(*Settings) error) error {
	return st.change(func(s *Settings) error {
		before := &Network{}
		if s.Network != nil {
			json.Unmarshal([]byte(jsonOf(s.Network)), before)
		}
		if err := do(s); err != nil || s.Network == nil {
			return err
		}
		n, me := s.Network, s.key()
		mark := Mark{V: max(n.clock()+1, time.Now().UnixMilli()), By: me, Term: n.Roles[me].Since}
		if !n.counts(mark) {
			return Problem("The tribe has not chosen you. This device may not change the network.")
		}
		sign := func(what signable) []byte { return ed25519.Sign(ed25519.NewKeyFromSeed(s.Seed), n.seal(what)) }
		if n.Gone == nil {
			n.Gone = map[string]Mark{}
		}
		for _, old := range before.Members {
			if _, ok := n.find(old.Key); !ok {
				n.Gone[old.Key] = Mark{V: mark.V}
			}
		}
		for _, old := range before.Services {
			if _, ok := n.service(old.Name); !ok {
				n.Gone[serviceID(old.Name)] = Mark{V: mark.V}
			}
		}
		// Whatever is new is signed here. So is what a Thumper did that just lost its role, as far as it is known.
		for what, m := range n.Gone {
			if m.Sig == nil || !n.counts(m) {
				m = mark
				m.V = max(n.Gone[what].V, 1)
				m.Sig = sign(removal{what, m})
				n.Gone[what] = m
			}
		}
		for i := range n.Members {
			m := &n.Members[i]
			old, had := before.find(m.Key)
			if m.Joined == 0 {
				m.Joined = mark.V
			}
			if !had || jsonOf(m.signedPart()) != jsonOf(old.signedPart()) || !n.counts(m.Mark) {
				m.Mark = mark
				m.Sig = sign(*m)
			}
		}
		for i := range n.Services {
			v := &n.Services[i]
			if old, had := before.service(v.Name); !had || jsonOf(*v) != jsonOf(old) || !n.counts(v.Mark) {
				device, _ := n.find(v.Device)
				v.Mark, v.Since = mark, device.Joined
				v.Sig = sign(*v)
			}
		}
		n.fillRoles()
		return nil
	})
}

// strip takes out what is only true at this moment.
func (n *Network) strip() {
	for i := range n.Members {
		n.Members[i].Online, n.Members[i].Now = false, nil
	}
}

// proof shows a device that it was removed: who has a role, and the signed removal. Nothing about the others.
func (n *Network) proof(key string) *Network {
	return &Network{ID: n.ID, Owner: n.Owner, Roles: n.Roles, Gone: map[string]Mark{key: n.Gone[key]}}
}

var errNothingNew = errors.New("nothing new")

// learn combines the list of another Thumper with ours. from is who sent it.
func (w *Worm) learn(n *Network, from string) {
	was := w.store.get()
	if n == nil || was.Network == nil || n.ID != was.Network.ID || n.Owner != was.Network.Owner || !sound(n) {
		return
	}
	if m, ok := was.Network.find(from); !ok || !m.leads() {
		return
	}
	seen := map[string][]string{}
	for _, m := range n.Members {
		if m.Online {
			seen[m.Key] = m.Now
			if m.leads() {
				seen[m.Key] = m.Addrs
			}
		}
	}
	n.strip()
	w.mu.Lock()
	w.seen[from] = seen
	w.mu.Unlock()
	err := w.store.change(func(s *Settings) error {
		if s.Network == nil {
			return errNothingNew
		}
		next := merge(s.Network, n)
		if jsonOf(next) == jsonOf(s.Network) {
			return errNothingNew
		}
		me, in := next.find(w.key)
		if !in {
			s.forget()
			return nil
		}
		if me.Thumper && !s.Thumper {
			s.Reach = me.Addrs
		}
		s.Network, s.Thumper = next, me.Thumper
		return nil
	})
	if err == nil {
		w.settle(was.Thumper)
	}
}

func (s *Settings) forget() {
	s.Network, s.Via, s.Thumper, s.Reach, s.Backup, s.Links = nil, "", false, nil, "", nil
}

// settle makes this device act on a list or role that just changed.
func (w *Worm) settle(wasThumper bool) {
	s := w.store.get()
	w.mu.Lock()
	if s.Network == nil {
		clear(w.seen)
		for _, c := range w.lines {
			go c.Close()
		}
	}
	if wasThumper && !s.Thumper {
		w.joinUntil = time.Time{}
		if w.pending != nil {
			w.pending.conn.Close()
		}
		for _, c := range w.stays { // they find the other Thumpers by themselves
			go c.Close()
		}
	}
	w.mu.Unlock()
	if s.Network == nil {
		w.cutOutgoing()
	}
	w.cutStrangers()
	w.syncDoors()
	if s.Thumper {
		go w.broadcast()
	}
	w.nudge()
}

// setRole makes another device a "thumper", a "backup" that may take over, or with "" an ordinary device.
// Only the owner code can do that. Sending a backup back to waiting needs no code, because it gives nobody more power.
func (w *Worm) setRole(key, what, code string) error {
	if key == w.key {
		return Problem("A Thumper can't unseat itself. Change this on another Thumper.")
	}
	if what != "" && what != "backup" && what != "thumper" {
		return Problem("No such rank in this tribe. Choose Thumper, backup or ordinary device.")
	}
	w.mu.Lock()
	reach := w.reaches[key]
	w.mu.Unlock()
	err := w.store.edit(func(s *Settings) error {
		if !s.Thumper {
			return Problem("Only a Thumper calls the worms. Change this on the Thumper.")
		}
		i := slices.IndexFunc(s.Network.Members, func(m Member) bool { return m.Key == key })
		if i < 0 {
			return Problem("That device vanished into the dunes. It is not in your network any more.")
		}
		m := &s.Network.Members[i]
		if m.Until > 0 && what != "" {
			return Problem("A guest can't lead the tribe. Let this device join for good first.")
		}
		if what == "backup" && s.Network.Roles[key].Role == "backup" {
			m.TookOver = 0
			return nil
		}
		if err := s.Network.grant(code, key, what); err != nil {
			return err
		}
		m.TookOver = 0
		if len(reach) > 0 {
			m.Addrs = reach
		}
		if what == "" {
			m.Addrs = nil
		}
		return nil
	})
	if err == nil {
		w.broadcast()
		w.nudge()
	}
	return err
}

// takeOver makes this approved backup a Thumper while no other one can be reached.
func (w *Worm) takeOver() error {
	w.mu.Lock()
	connected := len(w.lines) > 0
	w.mu.Unlock()
	if connected {
		return Problem("The thumper still beats. This device can reach a Thumper, so there is nothing to take over.")
	}
	err := w.store.edit(func(s *Settings) error {
		if s.Thumper {
			return Problem("The thumper already beats here. This device is a Thumper.")
		}
		if me, ok := s.Network.find(w.key); !ok || !me.Backup {
			return Problem("The tribe has not chosen you. Approve this device as a backup on the Thumper first.")
		}
		s.Thumper, s.Reach = true, w.here()
		for i := range s.Network.Members {
			if m := &s.Network.Members[i]; m.Key == w.key {
				m.TookOver, m.Addrs = s.Network.Roles[w.key].V, s.Reach
			}
		}
		return nil
	})
	if err == nil {
		w.nudge()
	}
	return err
}

// goodReach checks addresses that a device says it can be reached at.
func goodReach(addrs []string) bool {
	return len(addrs) > 0 && len(addrs) <= 4 && !slices.ContainsFunc(addrs, func(a string) bool { return !goodAddress(a) })
}

// goodAddress accepts an IP address or a web name, with a port. A name is for a Thumper that others reach from away.
func goodAddress(a string) bool {
	if _, err := netip.ParseAddrPort(a); err == nil {
		return true
	}
	host, port, err := net.SplitHostPort(a)
	n, bad := strconv.Atoi(port)
	return err == nil && bad == nil && n > 0 && n < 65536 && len(host) < 254 && siteRule.MatchString(host)
}

func (w *Worm) nudge() {
	select {
	case w.wake <- struct{}{}:
	default:
	}
}
