package main

import (
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"maps"
	"math/big"
	"net"
	"net/netip"
	"path/filepath"
	"slices"
	"strconv"
	"sync"
	"time"
)

const (
	wormPort = 47800
	small    = 4096    // the most a stranger may send in one message
	large    = 1 << 20 // the most a Thumper may send, which is thousands of devices
	beat     = 20 * time.Second
	quiet    = 60 * time.Second // offline after this much silence
)

// msg is everything Burrows say to each other outside of the apps' own data.
type msg struct {
	Type    string   `json:"type"`
	Name    string   `json:"name,omitempty"`
	To      string   `json:"to,omitempty"`
	ID      string   `json:"id,omitempty"`
	Port    int      `json:"port,omitempty"`
	Commit  []byte   `json:"commit,omitempty"`
	Nonce   []byte   `json:"nonce,omitempty"`
	Network *Network `json:"network,omitempty"`
	Exit    bool     `json:"exit,omitempty"`
	Filter  bool     `json:"filter,omitempty"`
	Reach   []string `json:"reach,omitempty"` // where the sender can be found if it ever is a Thumper
	Names   []string `json:"names,omitempty"` // services: that stopped, or that a linked network may use
	Size    int64    `json:"size,omitempty"`  // of a file
}

func send(c net.Conn, m msg) error {
	data, err := json.Marshal(m)
	if err != nil {
		return err
	}
	_, err = c.Write(append(binary.BigEndian.AppendUint32(nil, uint32(len(data))), data...))
	return err
}

// receive reads exactly one message, so whatever follows it stays in the connection for the app.
func receive(c net.Conn, limit uint32) (m msg, err error) {
	var size [4]byte
	if _, err = io.ReadFull(c, size[:]); err != nil {
		return
	}
	n := binary.BigEndian.Uint32(size[:])
	if n > limit {
		return m, errors.New("message too long")
	}
	data := make([]byte, n)
	if _, err = io.ReadFull(c, data); err != nil {
		return
	}
	err = json.Unmarshal(data, &m)
	return
}

type call struct {
	key    string // the only device that may answer
	answer chan net.Conn
}

// use is who has a connection, and to which service, or to which Soundworm offer ("exit" or "dns"), or "link" for a
// service that a linked network uses.
type use struct{ key, service, offer string }

// allowed tells whether the network as it is now still lets this connection exist.
func (u use) allowed(s Settings, me string) bool {
	if u.offer == "link" {
		l, ok := s.link(u.key)
		v, is := s.Network.service(u.service)
		return ok && is && slices.Contains(l.Share, u.service) && v.allows(me)
	}
	if m, ok := s.Network.find(u.key); !ok || m.expired() {
		return false
	}
	if u.offer != "" {
		return u.offer == "exit" && s.ExitOn || u.offer == "dns" && s.FilterOn
	}
	v, ok := s.Network.service(u.service)
	return u.service == "" || ok && v.Device == me && v.allows(u.key)
}

// Worm is this device: it answers other Burrows, stays in touch with a Thumper, or is one.
type Worm struct {
	store *Store
	key   string
	cert  tls.Certificate
	port  int    // where this device answers, set before serve
	web   string // where this device's browsers find the services, or "" if that is not running
	// handle gets connections from members, already encrypted between the two devices. name is the service asked for.
	handle func(c net.Conn, from Member, name string)

	dns   *DNS
	proxy string           // where this device's apps find the exit, or "" if that is not running
	alert func(why string) // the exit stopped and the owner has to decide

	// what counts as the internet, replaced in tests
	public func(netip.Addr) bool
	probes []string

	here  func() []string // where others can find this device
	hears string          // where a Thumper in connection mode listens for devices that look for one, or ""
	hails []string        // where to look for Thumpers, or nil for the whole home network
	inbox string          // the folder for files from other devices

	notify func(text string) // shows an alert on the screen, if there is one

	push sync.Mutex // keeps two news messages in order

	mu        sync.Mutex
	lines     map[string]net.Conn            // the open lines to the other Thumpers
	following map[string]bool                // who we keep trying to reach
	seen      map[string]map[string][]string // per other Thumper: who is online there, and at which addresses
	reaches   map[string][]string            // Thumper: where devices could be found if they were Thumpers
	stays     map[string]net.Conn            // Thumper: the devices that are online
	addrs     map[string]string              // Thumper: where those devices may be reached directly
	calls     map[string]call                // Thumper: devices that were asked to pick up
	open      map[net.Conn]use               // connections that end when that member may not have them any more
	joinUntil time.Time                      // Thumper: connection mode
	pending   *Pending
	wake      chan struct{}
	outgoing  map[net.Conn]struct{} // what this device has open through its exit
	farSilent bool                  // that Soundworm did not answer the last time
	far       []net.Conn            // idle lines to the Soundworm that does our lookups
	lastGood  time.Time             // Soundworm: when the internet last worked
	down      map[string][]string   // per device: its services that stopped
	troubles  map[string]trouble    // what did not work the last time we looked
	alerts    []Alert               // newest first
	doors     map[string]net.Listener
	podman    []string       // how to start podman, once found
	hailing   net.PacketConn // open while devices may look for this Thumper
}

func newWorm(store *Store, port int) (*Worm, error) {
	s := store.get()
	private := ed25519.NewKeyFromSeed(s.Seed)
	// The certificate only carries the key. Who a key belongs to is in the member list.
	about := &x509.Certificate{SerialNumber: big.NewInt(1), NotBefore: time.Now().AddDate(-1, 0, 0), NotAfter: time.Now().AddDate(100, 0, 0)}
	der, err := x509.CreateCertificate(rand.Reader, about, about, private.Public(), private)
	if err != nil {
		return nil, err
	}
	w := &Worm{store: store, key: s.key(), port: port, cert: tls.Certificate{Certificate: [][]byte{der}, PrivateKey: private},
		stays: map[string]net.Conn{}, addrs: map[string]string{}, calls: map[string]call{}, open: map[net.Conn]use{},
		lines: map[string]net.Conn{}, following: map[string]bool{}, seen: map[string]map[string][]string{}, reaches: map[string][]string{}, wake: make(chan struct{}, 1), outgoing: map[net.Conn]struct{}{},
		down: map[string][]string{}, troubles: map[string]trouble{}, doors: map[string]net.Listener{},
		public: isPublic, probes: []string{"9.9.9.9:443", "1.1.1.1:443"}, dns: newDNS(store, filepath.Dir(store.path))}
	w.dns.ask = w.lookup
	w.here = func() []string {
		if a := localAddress(port); a != "" {
			return []string{a}
		}
		return nil
	}
	return w, nil
}

// ---------- encryption ----------

func keyOf(cs tls.ConnectionState) string {
	if len(cs.PeerCertificates) > 0 {
		if k, ok := cs.PeerCertificates[0].PublicKey.(ed25519.PublicKey); ok {
			return keyText(k)
		}
	}
	return ""
}

// secure is TLS 1.3 where both sides prove their key. want is the key the other side must have, or "" to find out.
// The usual website check is off because these certificates have no names. VerifyConnection checks the key instead,
// and TLS itself makes the other side prove that it owns that key.
func (w *Worm) secure(want string) *tls.Config {
	return &tls.Config{Certificates: []tls.Certificate{w.cert}, MinVersion: tls.VersionTLS13, NextProtos: []string{"burrow/1"},
		ClientAuth: tls.RequireAnyClientCert, InsecureSkipVerify: true, SessionTicketsDisabled: true,
		VerifyConnection: func(cs tls.ConnectionState) error {
			if key := keyOf(cs); key == "" || want != "" && key != want {
				return errors.New("this is a different device")
			}
			return nil
		}}
}

func (w *Worm) reach(ctx context.Context, addr, want string) (*tls.Conn, error) {
	config := w.secure(want)
	if host, _, err := net.SplitHostPort(addr); err == nil {
		config.ServerName = host // only names are sent, and a shared public address needs them to find the Thumper
	}
	c, err := (&tls.Dialer{Config: config}).DialContext(ctx, "tcp", addr)
	if err != nil {
		return nil, err
	}
	return c.(*tls.Conn), nil
}

// ---------- who is in the network ----------

// network is the member list with who is online right now, or nil without a network.
func (w *Worm) network() *Network {
	n := w.news()
	if n == nil {
		return nil
	}
	n.distinct()
	w.mu.Lock()
	defer w.mu.Unlock()
	for i := range n.Members {
		m := &n.Members[i]
		m.Online = m.Online || w.lines[m.Key] != nil
		m.Addrs, m.Now = append(m.Addrs, m.Now...), nil
		for _, seen := range w.seen {
			addrs, ok := seen[m.Key]
			m.Online = m.Online || ok
			for _, a := range addrs {
				if !slices.Contains(m.Addrs, a) {
					m.Addrs = append(m.Addrs, a)
				}
			}
		}
	}
	return n
}

// news is the member list with only what this device knows first-hand, so Thumpers don't repeat old news to each other.
func (w *Worm) news() *Network {
	s := w.store.get()
	if s.Network == nil || !s.Thumper {
		return s.Network
	}
	w.mu.Lock()
	defer w.mu.Unlock()
	for i := range s.Network.Members {
		m := &s.Network.Members[i]
		m.Online = m.Key == w.key || w.stays[m.Key] != nil
		if a := w.addrs[m.Key]; !m.leads() && m.Online && a != "" {
			m.Now = []string{a}
		}
	}
	return s.Network
}

func wasIn(n *Network, key string) (gone bool) {
	if n != nil {
		_, gone = n.Gone[key]
	}
	return
}

// track lets a connection be cut when its member loses access. False if that happened already.
func (w *Worm) track(c net.Conn, u use) bool {
	w.mu.Lock()
	defer w.mu.Unlock()
	if !u.allowed(w.store.get(), w.key) {
		c.Close()
		return false
	}
	w.open[c] = u
	return true
}

func (w *Worm) untrack(c net.Conn) {
	w.mu.Lock()
	delete(w.open, c)
	w.mu.Unlock()
	c.Close()
}

// cutStrangers ends every connection that is no longer allowed.
func (w *Worm) cutStrangers() {
	s := w.store.get()
	w.mu.Lock()
	defer w.mu.Unlock()
	for c, u := range w.open {
		if !u.allowed(s, w.key) {
			go c.Close() // saying goodbye can take a moment on a dead connection
		}
	}
}

// remove takes a device out of the network, right away and for good.
func (w *Worm) remove(key, code string) error {
	if key == w.key {
		return Problem("A Thumper can't bury itself. Remove the other devices, or reset this one.")
	}
	err := w.store.edit(func(s *Settings) error {
		if !s.Thumper {
			return Problem("Only a Thumper calls the worms. Remove devices on the Thumper.")
		}
		if m, _ := s.Network.find(key); m.leads() {
			if err := s.Network.grant(code, key, ""); err != nil {
				return err
			}
		}
		dropMember(s.Network, key)
		return nil
	})
	if err != nil {
		return err
	}
	proof := w.store.get().Network.proof(key)
	w.mu.Lock()
	lines := []net.Conn{w.stays[key], w.lines[key]}
	w.mu.Unlock()
	for _, c := range lines {
		if c != nil {
			tell(c, msg{Type: "removed", Network: proof})
		}
	}
	w.cutStrangers()
	w.broadcast()
	return nil
}

// leave takes this device out of its network. When the last Thumper leaves, the network ends.
func (w *Worm) leave() error {
	was := w.store.get()
	if was.Network == nil {
		return Problem("This worm rides alone. It is not in a network.")
	}
	me, _ := was.Network.find(w.key)
	goesOn := was.Network.others(w.key)
	if me.leads() {
		err := w.store.edit(func(s *Settings) error {
			if s.Network == nil {
				return errNothingNew
			}
			for _, m := range s.Network.Members {
				if goesOn == (m.Key == w.key) { // either only this device goes, or everybody else does
					dropMember(s.Network, m.Key)
				}
			}
			return nil
		})
		if err != nil {
			return err
		}
		if goesOn {
			w.broadcast()
		}
	}
	left := w.store.get().Network
	lines := map[net.Conn]msg{}
	w.mu.Lock()
	for key, c := range w.stays {
		lines[c] = msg{Type: "beat"}
		if me.leads() && !goesOn {
			lines[c] = msg{Type: "removed", Network: left.proof(key)}
		}
	}
	for _, c := range w.lines {
		lines[c] = msg{Type: "leave"}
		if me.leads() { // only its own signature can take it off the list
			lines[c] = msg{Type: "network", Network: left.proof(w.key)}
		}
	}
	w.mu.Unlock()
	if err := w.store.change(func(s *Settings) error { s.forget(); return nil }); err != nil {
		return err
	}
	for c, goodbye := range lines {
		tell(c, goodbye)
		c.Close()
	}
	w.settle(was.Thumper)
	return nil
}

// setPort changes the port other devices connect to, and points this Thumper's own addresses at it. It takes effect
// when Burrow restarts, which the page does right after.
func (w *Worm) setPort(port int) error {
	if port < 1 || port > 65535 || port == pagePort || port == proxyPort {
		return Problem("No tunnel leads there. Choose a port from 1 to 65535 that Burrow doesn't already use.")
	}
	l, err := net.Listen("tcp", net.JoinHostPort("", strconv.Itoa(port)))
	if err != nil {
		return Problem(fmt.Sprintf("That gate is taken. Another program is using port %d, so pick another.", port))
	}
	l.Close()
	save := w.store.change
	if w.store.get().Thumper && w.store.get().Network != nil {
		save = w.store.edit // a Thumper also signs its new address for the others
	}
	err = save(func(s *Settings) error {
		s.Port = port
		for i, a := range s.Reach {
			if ap, e := netip.ParseAddrPort(a); e == nil {
				s.Reach[i] = netip.AddrPortFrom(ap.Addr(), uint16(port)).String()
			}
		}
		if s.Thumper && s.Network != nil {
			if i := slices.IndexFunc(s.Network.Members, func(m Member) bool { return m.Key == s.key() }); i >= 0 {
				s.Network.Members[i].Addrs = s.Reach
			}
		}
		return nil
	})
	if err == nil && w.store.get().Thumper {
		w.broadcast()
	}
	return err
}

func dropMember(n *Network, key string) {
	n.Members = slices.DeleteFunc(slices.Clone(n.Members), func(m Member) bool { return m.Key == key })
	n.Services = slices.DeleteFunc(n.Services, func(v Service) bool { return v.Device == key })
	for i := range n.Services {
		v := &n.Services[i]
		v.Allow = slices.DeleteFunc(v.Allow, func(k string) bool { return k == key })
	}
}

// hello checks the encrypted connection to another device from end to end.
func (w *Worm) hello(ctx context.Context, key string) (string, error) {
	start := time.Now()
	c, err := w.dial(ctx, key, "") // no service can have an empty name
	if err != nil {
		return "", err
	}
	defer c.Close()
	c.SetDeadline(time.Now().Add(5 * time.Second))
	c.(*tls.Conn).CloseWrite() // nothing more to say, so the other side can answer and hang up
	text, err := io.ReadAll(io.LimitReader(c, small))
	if err != nil {
		return "", Problem("The sand swallowed the answer. The device stopped responding.")
	}
	return fmt.Sprintf("%s (%d ms)", text, time.Since(start).Milliseconds()), nil
}

// ---------- answering ----------

func (w *Worm) serve(l net.Listener) {
	strangers := make(chan struct{}, 200) // connections that have not said who they are
	for {
		c, err := l.Accept()
		if errors.Is(err, net.ErrClosed) {
			return
		}
		if err != nil {
			time.Sleep(100 * time.Millisecond)
			continue
		}
		select {
		case strangers <- struct{}{}:
			go w.answer(c, func() { <-strangers })
		default:
			c.Close()
		}
	}
}

// answer finds out who is there and what they want. known is called once that is clear.
func (w *Worm) answer(raw net.Conn, known func()) {
	raw.SetDeadline(time.Now().Add(10 * time.Second))
	c := tls.Server(raw, w.secure(""))
	m, err := receive(c, small)
	known()
	if err != nil {
		raw.Close()
		return
	}
	s, key := w.store.get(), keyOf(c.ConnectionState())
	from, isMember := s.Network.find(key)
	isMember = isMember && !from.expired()
	switch {
	case m.Type == "join" || m.Type == "link":
		w.answerJoin(c, key, m)
	case m.Type == "linked" || m.Type == "unlink":
		w.answerLink(c, key, m)
	case !isMember:
		// Another Thumper may have let this device in without us knowing yet, so only a real removal is called that.
		if s.Thumper && wasIn(s.Network, key) {
			send(c, msg{Type: "removed", Network: s.Network.proof(key)})
		} else if s.Thumper {
			send(c, msg{Type: "no", Name: "stranger"})
		}
		c.Close()
	case m.Type == "stay" && s.Thumper:
		w.hold(c, key, m)
	case m.Type == "call" && s.Thumper:
		w.connect(c, key, m.To)
	case m.Type == "answer" && s.Thumper:
		w.pickUp(c, key, m.ID)
	case m.Type == "exit":
		w.letOut(c, from, m.Name)
	case m.Type == "dns":
		w.lookUpFor(c, from)
	case m.Type == "file":
		w.takeFile(c, from, m)
	case m.Type == "direct" && isService(s.Network, m.Name):
		w.host(c, key, m.Name)
	case m.Type == "direct" && w.handle != nil:
		if send(c, msg{Type: "ok"}) != nil || !w.track(c, use{key: key}) {
			c.Close()
			return
		}
		c.SetDeadline(time.Time{})
		w.handle(c, from, m.Name)
		w.untrack(c)
	default:
		c.Close()
	}
}

// ---------- Thumper ----------

func tell(c net.Conn, m msg) {
	c.SetWriteDeadline(time.Now().Add(5 * time.Second))
	if send(c, m) != nil {
		go c.Close()
	}
}

// hold keeps the line to an online device open.
func (w *Worm) hold(c net.Conn, key string, hi msg) {
	if !w.track(c, use{key: key}) {
		return
	}
	w.mu.Lock()
	if old := w.stays[key]; old != nil {
		go old.Close()
	}
	w.stays[key] = c
	delete(w.reaches, key)
	if goodReach(hi.Reach) {
		w.reaches[key] = hi.Reach
	}
	delete(w.addrs, key)
	if hi.Port > 0 && hi.Port < 65536 {
		w.addrs[key] = netip.AddrPortFrom(addrOf(c.RemoteAddr()), uint16(hi.Port)).String()
	}
	w.mu.Unlock()
	w.offered(key, hi)
	w.broadcast()
	for {
		c.SetReadDeadline(time.Now().Add(quiet))
		limit := uint32(small)
		if from, _ := w.store.get().Network.find(key); from.leads() {
			limit = large
		}
		m, err := receive(c, limit)
		if err != nil {
			break
		}
		switch m.Type { // from another Thumper
		case "network", "removed":
			w.learn(m.Network, key)
		}
		if m.Type == "leave" {
			w.remove(key, "")
			break
		}
		if m.Type == "offer" {
			w.offered(key, m)
			w.broadcast()
		}
		tell(c, msg{Type: "beat"})
	}
	w.untrack(c)
	w.mu.Lock()
	gone := w.stays[key] == c
	if gone {
		delete(w.stays, key)
		delete(w.addrs, key)
	}
	w.mu.Unlock()
	if gone {
		w.broadcast()
	}
}

// broadcast tells every online device, and the other Thumpers, who is in the network and who is online.
func (w *Worm) broadcast() {
	w.push.Lock()
	defer w.push.Unlock()
	n := w.news()
	if n == nil {
		return
	}
	w.mu.Lock()
	lines := make([]net.Conn, 0, len(w.stays)+len(w.lines))
	for _, c := range w.lines {
		lines = append(lines, c)
	}
	for _, c := range w.stays {
		lines = append(lines, c)
	}
	w.mu.Unlock()
	var all sync.WaitGroup
	for _, c := range lines {
		all.Go(func() { tell(c, msg{Type: "network", Network: n}) })
	}
	all.Wait()
}

// ring asks an online device to call back, and returns that connection.
func (w *Worm) ring(key string) (net.Conn, error) {
	id, answer := rand.Text(), make(chan net.Conn, 1)
	w.mu.Lock()
	line := w.stays[key]
	if line != nil {
		w.calls[id] = call{key, answer}
	}
	w.mu.Unlock()
	if line == nil {
		return nil, Problem("That worm sleeps deep. The device is offline.")
	}
	tell(line, msg{Type: "ring", ID: id})
	select {
	case c := <-answer:
		return c, nil
	case <-time.After(8 * time.Second):
	}
	w.mu.Lock()
	_, waiting := w.calls[id]
	delete(w.calls, id)
	w.mu.Unlock()
	if !waiting { // it picked up in the last moment
		return <-answer, nil
	}
	return nil, Problem("The thumper beats, but no worm comes. The device did not answer.")
}

func (w *Worm) pickUp(c net.Conn, key, id string) {
	w.mu.Lock()
	asked, ok := w.calls[id]
	ok = ok && asked.key == key
	if ok {
		delete(w.calls, id)
	}
	w.mu.Unlock()
	if !ok {
		c.Close()
		return
	}
	c.SetDeadline(time.Time{})
	asked.answer <- c
}

// connect joins two devices that can't reach each other. They encrypt between themselves, so nothing here is readable.
func (w *Worm) connect(c net.Conn, from, to string) {
	c.SetDeadline(time.Now().Add(20 * time.Second))
	other, err := w.ring(to)
	if err != nil {
		send(c, msg{Type: "no", Name: "offline"})
		c.Close()
		return
	}
	if send(c, msg{Type: "ok"}) == nil && w.track(c, use{key: from}) && w.track(other, use{key: to}) {
		c.SetDeadline(time.Time{})
		join(c, other)
	}
	w.untrack(c)
	w.untrack(other)
}

// ---------- every other Burrow ----------

const retry = 10 * time.Second

// leaders are the devices to stay connected to: every Thumper, and the backups too while none of those answers.
func (w *Worm) leaders() (keys []string) {
	s := w.store.get()
	if s.Network == nil {
		return nil
	}
	w.mu.Lock()
	defer w.mu.Unlock()
	for _, m := range s.Network.Members {
		if m.Key != w.key && (m.Thumper || m.Backup && len(w.lines) == 0) {
			keys = append(keys, m.Key)
		}
	}
	return
}

// keepInTouch stays connected to all Thumpers until ctx ends, so when one goes the others are already there.
func (w *Worm) keepInTouch(ctx context.Context) {
	for ctx.Err() == nil {
		for _, key := range w.leaders() {
			w.mu.Lock()
			busy := w.following[key]
			w.following[key] = true
			w.mu.Unlock()
			if !busy {
				go w.follow(ctx, key)
			}
		}
		select {
		case <-ctx.Done():
		case <-w.wake:
		case <-time.After(5 * time.Second):
		}
	}
}

func (w *Worm) follow(ctx context.Context, key string) {
	wait := time.Second
	for ctx.Err() == nil && slices.Contains(w.leaders(), key) {
		start := time.Now()
		w.stay(ctx, key)
		if time.Since(start) > quiet {
			wait = time.Second
		}
		select {
		case <-ctx.Done():
		case <-time.After(wait):
			wait = min(wait*2, retry)
		}
	}
	w.mu.Lock()
	delete(w.following, key)
	w.mu.Unlock()
}

// toThumper connects to one Thumper.
func (w *Worm) toThumper(ctx context.Context, key string) (*tls.Conn, error) {
	s := w.store.get()
	m, _ := s.Network.find(key)
	for _, addr := range append(m.Addrs, s.Via) {
		if addr == "" {
			continue
		}
		try, cancel := context.WithTimeout(ctx, 5*time.Second)
		c, err := w.reach(try, addr, key)
		cancel()
		if err == nil {
			return c, nil
		}
	}
	return nil, Problem("No thumper beats out there. This device can't reach its Thumper.")
}

// offer is what this device tells the Thumpers about itself.
func (w *Worm) offer(kind string) msg {
	s := w.store.get()
	w.mu.Lock()
	down := w.down[w.key]
	w.mu.Unlock()
	hi := msg{Type: kind, Port: w.port, Exit: s.ExitOn, Filter: s.FilterOn, Reach: s.Reach, Names: down}
	if !s.Thumper {
		hi.Reach = w.here()
	}
	return hi
}

func (w *Worm) stay(ctx context.Context, key string) {
	c, err := w.toThumper(ctx, key)
	if err != nil {
		return
	}
	defer c.Close()
	defer context.AfterFunc(ctx, func() { c.Close() })()
	tell(c, w.offer("stay"))
	done := make(chan struct{})
	defer close(done)
	go func() {
		for {
			select {
			case <-done:
				return
			case <-time.After(beat):
				tell(c, msg{Type: "beat"})
			}
		}
	}()
	defer func() {
		w.mu.Lock()
		if w.lines[key] == c {
			delete(w.lines, key)
			delete(w.seen, key)
		}
		w.mu.Unlock()
		w.nudge()
	}()
	for first := true; ; first = false {
		c.SetReadDeadline(time.Now().Add(quiet))
		m, err := receive(c, large)
		if err != nil || m.Type == "no" || w.store.get().Network == nil { // a backup that did not take over hangs up
			return
		}
		if m.Type == "removed" {
			w.learn(m.Network, key)
			return
		}
		if first {
			w.mu.Lock()
			w.lines[key] = c
			w.mu.Unlock()
			tell(c, w.offer("offer")) // in case something changed meanwhile
			if w.store.get().Thumper {
				tell(c, msg{Type: "network", Network: w.news()})
			}
		}
		switch m.Type {
		case "network":
			w.learn(m.Network, key)
		case "ring":
			go w.callBack(ctx, key, m.ID)
		}
	}
}

// fits checks a member list that came from a Thumper before it is believed.
func fits(n *Network, thumper, me string) bool {
	if n == nil || !sound(n) {
		return false
	}
	n = merge(n, n) // only what is properly signed
	t, ok := n.find(thumper)
	_, in := n.find(me)
	return ok && t.Thumper && in
}

// sound checks a member list from outside for anything that can't be right.
func sound(n *Network) bool {
	// Nobody may use up the future, or nothing newer could ever follow.
	if !idRule.MatchString(n.ID) || n.clock() > time.Now().Add(24*time.Hour).UnixMilli() {
		return false
	}
	keys := map[string]bool{}
	for _, m := range n.Members {
		if !nameRule.MatchString(m.Name) || m.Key == "" || keys[m.Key] {
			return false
		}
		keys[m.Key] = true
	}
	services := map[string]bool{}
	for _, s := range n.Services {
		if s.Device == "" || !nameRule.MatchString(s.Name) || services[s.Name] || !portAllowed(s.Port) {
			return false
		}
		services[s.Name] = true
	}
	return true
}

// callBack answers a ring: it calls the Thumper, which joins this connection to the device that asked.
func (w *Worm) callBack(ctx context.Context, thumper, id string) {
	c, err := w.toThumper(ctx, thumper)
	if err != nil {
		return
	}
	defer c.Close()
	if send(c, msg{Type: "answer", ID: id}) == nil {
		w.answer(c, func() {})
	}
}

// dial connects to a service on another member: directly if possible, otherwise through a Thumper.
func (w *Worm) dial(ctx context.Context, key, name string) (net.Conn, error) {
	return w.request(ctx, key, msg{Type: "direct", Name: name}, 10*time.Second)
}

// request connects to another member and asks for something, waiting that long for its answer.
func (w *Worm) request(ctx context.Context, key string, m msg, wait time.Duration) (net.Conn, error) {
	ctx, cancel := context.WithTimeout(ctx, 20*time.Second)
	defer cancel()
	to, ok := w.network().find(key)
	if !ok {
		return nil, Problem("That device vanished into the dunes. It is not in your network any more.")
	}
	w.mu.Lock()
	connected := w.lines[key] != nil
	w.mu.Unlock()
	if connected { // a Thumper we already reach, so there is no better way than waiting for it
		if c, err := w.toThumper(ctx, key); err == nil {
			return begin(c, m, wait)
		}
	}
	for _, addr := range to.Addrs {
		try, stop := context.WithTimeout(ctx, 1500*time.Millisecond)
		c, err := w.reach(try, addr, key)
		stop()
		if err == nil {
			return begin(c, m, wait)
		}
	}
	var raw net.Conn
	var err error
	w.mu.Lock()
	here := w.stays[key] != nil
	w.mu.Unlock()
	if here {
		raw, err = w.ring(key)
	} else {
		raw, err = w.ask(ctx, key)
	}
	if err != nil {
		return nil, err
	}
	c := tls.Client(raw, w.secure(key))
	if err := c.HandshakeContext(ctx); err != nil {
		raw.Close()
		return nil, Problem("The thumper beats, but no worm comes. The device did not answer.")
	}
	return begin(c, m, wait)
}

// ask has a Thumper join us to another device.
func (w *Worm) ask(ctx context.Context, key string) (net.Conn, error) {
	w.mu.Lock()
	thumpers := slices.Collect(maps.Keys(w.lines))
	w.mu.Unlock()
	if len(thumpers) == 0 {
		return nil, Problem("No thumper beats out there. This device can't reach its Thumper.")
	}
	for _, thumper := range thumpers {
		if thumper == key {
			continue
		}
		c, err := w.toThumper(ctx, thumper)
		if err != nil {
			continue
		}
		c.SetDeadline(time.Now().Add(15 * time.Second))
		if send(c, msg{Type: "call", To: key}) == nil {
			if m, err := receive(c, small); err == nil && m.Type == "ok" {
				c.SetDeadline(time.Time{})
				return c, nil
			}
		}
		c.Close()
	}
	return nil, Problem("That worm sleeps deep. The device is offline.")
}

// refused is why a Soundworm did not connect us.
type refused string

func (r refused) Error() string { return string(r) }

func begin(c net.Conn, want msg, wait time.Duration) (net.Conn, error) {
	c.SetDeadline(time.Now().Add(wait))
	if send(c, want) == nil {
		m, err := receive(c, small)
		if err == nil && m.Type == "ok" {
			c.SetDeadline(time.Time{})
			return c, nil
		}
		if err == nil && want.Type == "exit" && m.Type == "no" {
			c.Close()
			return nil, refused(m.Name)
		}
		if err == nil && m.Name == "down" {
			c.Close()
			return nil, errDown
		}
	}
	c.Close()
	return nil, Problem("The worm turned away. The device refused this connection.")
}

// ---------- small things ----------

// join passes everything both ways, and lets one side finish sending while the other still answers.
func join(a, b net.Conn) {
	defer a.Close()
	defer b.Close()
	var both sync.WaitGroup
	for _, way := range [][2]net.Conn{{a, b}, {b, a}} {
		both.Go(func() {
			_, err := io.Copy(way[0], way[1])
			if half, ok := way[0].(interface{ CloseWrite() error }); ok && err == nil {
				half.CloseWrite()
			} else {
				a.Close()
				b.Close()
			}
		})
	}
	both.Wait()
}

// localAddress is this device's address on the home network. Nothing is sent to find it.
func localAddress(port int) string {
	c, err := net.Dial("udp4", "9.9.9.9:53")
	if err != nil {
		return ""
	}
	defer c.Close()
	return net.JoinHostPort(addrOf(c.LocalAddr()).String(), strconv.Itoa(port))
}
