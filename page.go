package main

import (
	"bytes"
	"context"
	"crypto/rand"
	_ "embed"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"runtime"
	"slices"
	"sync"
	"time"
)

const (
	pagePort  = 47880
	signedFor = 12 * time.Hour
	maxWrong  = 5 // Windows locks the account at 10 wrong passwords, so stop well before that
	pauseFor  = 10 * time.Minute
)

//go:embed page.html
var pageHTML []byte

// Page is the app window's side of Burrow. It only answers this PC, and only after signing in.
type Page struct {
	w     *Worm
	check func(password string) (bool, error)
	// again and quit end this run; again starts a new one with the restored settings
	again, quit func()

	mu      sync.Mutex
	tokens  map[string]time.Time
	wrong   int
	blocked time.Time
	seen    time.Time // when an open window last asked for the state
}

// watched tells whether the owner has the page in view. A hidden window stops asking for the state.
func (p *Page) watched() bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	return time.Since(p.seen) < 4*time.Second
}

type request struct {
	Password, Address, Code, Key, Name, File string
	Yes                                      bool
	Service                                  Service
	Exit, Filter                             bool
	Upstream, Role, Owner                    string
	Ads                                      Ads
	Op                                       string
	Container                                Container
	Names                                    []string
	Days                                     int
	Port                                     int
}

type check struct {
	OK   bool   `json:"ok"`
	Text string `json:"text"`
}

func newPage(w *Worm, again, quit func()) *Page {
	return &Page{w: w, check: checkPassword, again: again, quit: quit, tokens: map[string]time.Time{}}
}

func (p *Page) serve(ctx context.Context, l net.Listener) {
	s := &http.Server{Handler: p, ReadTimeout: 15 * time.Second, WriteTimeout: 40 * time.Second, MaxHeaderBytes: 1 << 14,
		ErrorLog: log.New(io.Discard, "", 0)}
	defer context.AfterFunc(ctx, func() { s.Close() })()
	s.Serve(l)
}

func (p *Page) ServeHTTP(out http.ResponseWriter, r *http.Request) {
	h := out.Header()
	h.Set("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'")
	h.Set("X-Content-Type-Options", "nosniff")
	h.Set("Referrer-Policy", "no-referrer")
	h.Set("Cache-Control", "no-store")
	// A website can point its own name at 127.0.0.1, so only a real address of this device counts. The port may differ,
	// because the page of a server is opened through a tunnel.
	here := r.Host
	if at, err := netip.ParseAddrPort(here); err != nil || !at.Addr().IsLoopback() {
		http.Error(out, "wrong address", http.StatusForbidden)
		return
	}
	if r.URL.Path == "/" && r.Method == http.MethodGet {
		h.Set("Content-Type", "text/html; charset=utf-8")
		out.Write(bytes.Replace(pageHTML, []byte(`data-os=""`), []byte(`data-os="`+runtime.GOOS+`"`), 1))
		return
	}
	if r.Method != http.MethodPost || r.Header.Get("Origin") != "http://"+here {
		http.Error(out, "not allowed", http.StatusForbidden)
		return
	}
	h.Set("Content-Type", "application/json")
	token := r.Header.Get("X-Burrow")
	if r.URL.Path != "/login" && !p.signedIn(token) {
		out.WriteHeader(http.StatusUnauthorized)
		json.NewEncoder(out).Encode(map[string]string{"error": "Sign in first."})
		return
	}
	if r.URL.Path == "/send" { // the file itself, not a request like the others
		control := http.NewResponseController(out)
		control.SetReadDeadline(time.Time{}) // the encrypted line gives up when nothing moves
		control.SetWriteDeadline(time.Time{})
		name, _ := url.PathUnescape(r.Header.Get("X-Name"))
		p.reply(out, nil, p.w.sendFile(r.Context(), r.Header.Get("X-To"), name, r.ContentLength, r.Body))
		return
	}
	var in request
	if json.NewDecoder(http.MaxBytesReader(out, r.Body, large)).Decode(&in) != nil {
		http.Error(out, "unreadable", http.StatusBadRequest)
		return
	}
	if r.URL.Path == "/podman" || r.URL.Path == "/browsers" { // a download, or Windows asking the owner something
		http.NewResponseController(out).SetWriteDeadline(time.Now().Add(10 * time.Minute))
	}
	answer, err := p.do(r.Context(), r.URL.Path, token, in)
	p.reply(out, answer, err)
}

func (p *Page) reply(out http.ResponseWriter, answer any, err error) {
	if err != nil {
		var known Problem
		if !errors.As(err, &known) {
			known = Problem("A sandstorm hit Burrow: " + err.Error())
		}
		out.WriteHeader(http.StatusBadRequest)
		answer = map[string]string{"error": string(known)}
	}
	if answer == nil {
		answer = struct{}{}
	}
	json.NewEncoder(out).Encode(answer)
}

func (p *Page) signedIn(token string) bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	return time.Now().Before(p.tokens[token])
}

func (p *Page) login(password string) (string, error) {
	p.mu.Lock()
	defer p.mu.Unlock() // one at a time, so many tries at once can't slip past the count
	if wait := time.Until(p.blocked); wait > 0 {
		return "", Problem(fmt.Sprintf("The gate is sealed after too many wrong passwords. Try again in %d minutes.", int(wait.Minutes())+1))
	}
	ok, err := p.check(password)
	if err != nil {
		return "", err
	}
	if !ok {
		p.wrong++
		if p.wrong >= maxWrong {
			p.wrong, p.blocked = 0, time.Now().Add(pauseFor)
		}
		return "", Problem("The sietch does not know you. That is not the password you sign in to this device with. A PIN does not work here.")
	}
	p.wrong = 0
	for t, end := range p.tokens {
		if time.Now().After(end) {
			delete(p.tokens, t)
		}
	}
	token := rand.Text()
	p.tokens[token] = time.Now().Add(signedFor)
	return token, nil
}

func (p *Page) do(ctx context.Context, path, token string, in request) (any, error) {
	w := p.w
	switch path {
	case "/login":
		token, err := p.login(in.Password)
		return map[string]string{"token": token}, err
	case "/logout":
		p.mu.Lock()
		delete(p.tokens, token)
		p.mu.Unlock()
		return nil, nil
	case "/state":
		p.mu.Lock()
		p.seen = time.Now()
		p.mu.Unlock()
		return p.state(), nil
	case "/thumper":
		addrs := []string{}
		if in.Address != "" {
			for _, a := range addresses(in.Address) {
				addrs = append(addrs, withPort(a))
			}
			if !goodReach(addrs) {
				return nil, Problem("That map leads nowhere. Use an address such as 192.168.1.20, or up to four with commas between them.")
			}
		} else if a := localAddress(w.port); a != "" {
			addrs = append(addrs, a)
		}
		code, err := w.store.becomeThumper(addrs)
		if err != nil {
			return nil, err
		}
		w.broadcast()
		return map[string]string{"code": code}, nil
	case "/port":
		if err := w.setPort(in.Port); err != nil {
			return nil, err
		}
		time.AfterFunc(300*time.Millisecond, p.again)
		return nil, nil
	case "/open":
		return nil, w.allowJoining(in.Yes)
	case "/join":
		return nil, w.join(ctx, withPort(in.Address))
	case "/find":
		return map[string]any{"found": w.findThumpers()}, nil
	case "/link":
		return nil, w.link(ctx, withPort(in.Address))
	case "/unlink":
		return nil, w.unlink(in.Key)
	case "/share":
		return nil, w.share(in.Key, in.Names)
	case "/theirs":
		names, err := w.theirs(in.Key)
		return map[string]any{"names": names}, err
	case "/door":
		return nil, w.setDoor(in.Key, in.Name, in.Yes)
	case "/podman":
		return w.containers(ctx, in.Op, in.Container)
	case "/certificate":
		_, _, err := w.authority()
		return nil, err
	case "/startup":
		return nil, setStartup(in.Yes)
	case "/browsers":
		return nil, w.setBrowsers(in.Yes)
	case "/popups":
		return nil, w.store.change(func(s *Settings) error { s.NoPopups = !in.Yes; return nil })
	case "/files":
		return nil, w.store.change(func(s *Settings) error { s.NoFiles = !in.Yes; return nil })
	case "/decide":
		if err := w.guestFor(in.Code, in.Days); err != nil {
			return nil, err
		}
		return nil, w.decide(in.Code, in.Yes)
	case "/hello":
		text, err := w.hello(ctx, in.Key)
		return map[string]string{"text": text}, err
	case "/remove":
		return nil, w.remove(in.Key, in.Owner)
	case "/role":
		return nil, w.setRole(in.Key, in.Role, in.Owner)
	case "/takeover":
		return nil, w.takeOver()
	case "/service":
		return nil, w.setService(in.Service, in.Yes)
	case "/unservice":
		return nil, w.dropService(in.Name)
	case "/visit":
		if runtime.GOOS == "android" { // the app opens it
			_, _, err := w.authority()
			return map[string]string{"url": w.url(in.Name)}, err
		}
		return nil, w.visit(in.Name)
	case "/exit":
		return nil, w.setExit(in.Key)
	case "/browse":
		return nil, w.browse()
	case "/resolver":
		return nil, w.setResolver(in.Key)
	case "/offers":
		return nil, w.setOffers(in.Exit, in.Filter, in.Upstream)
	case "/ads":
		if err := w.dns.setAds(in.Ads); err != nil {
			return nil, err
		}
		go w.dns.fetchLists()
		return nil, nil
	case "/leave":
		return nil, w.leave()
	case "/rename":
		return nil, w.store.change(func(s *Settings) error {
			if s.Network != nil {
				return Problem("The tribe knows you by this name. Leave the network before changing it.")
			}
			s.Name = cleanName(in.Name)
			return nil
		})
	case "/recovery":
		file, err := w.makeRecovery(in.Owner)
		return map[string]string{"file": file}, err
	case "/restore":
		if err := w.restore(in.File, in.Code); err != nil {
			return nil, err
		}
		time.AfterFunc(300*time.Millisecond, p.again) // after this answer has been sent
		return nil, nil
	case "/quit":
		time.AfterFunc(300*time.Millisecond, p.quit)
		return nil, nil
	}
	return nil, Problem("Nothing but sand here. Burrow does not know that button.")
}

func withPort(addr string) string {
	if _, _, err := net.SplitHostPort(addr); err != nil {
		return net.JoinHostPort(addr, fmt.Sprint(wormPort))
	}
	return addr
}

func (p *Page) state() any {
	s, n := p.w.store.get(), p.w.network()
	p.w.mu.Lock()
	open := max(0, int(time.Until(p.w.joinUntil).Seconds()))
	p.w.mu.Unlock()
	zone := ""
	if n != nil {
		zone = n.zone()
	}
	checks := health(s, n, localAddress(p.w.port))
	type shown struct {
		Service
		Owner string `json:"owner"`
		URL   string `json:"url"`
		Mine  bool   `json:"mine"` // this device may open it
	}
	services := []shown{}
	if n != nil {
		if p.w.web == "" {
			checks = append(checks, check{false, "Service addresses are off on this device, because another program uses 127.0.0.77. Close it and start Burrow again."})
		}
		for _, v := range n.Services {
			if s.Thumper || v.allows(s.key()) {
				owner, _ := n.find(v.Device)
				services = append(services, shown{v, owner.Name, p.w.url(v.Name), v.allows(s.key())})
			}
		}
		n.Services = nil // only the ones this device may see, below
	}
	if p.w.proxy == "" {
		checks = append(checks, check{false, "The connection point for apps is off, because another program uses its port. Exits can't be used until it is closed."})
	}
	if s.Paused != "" {
		checks = append(checks, check{false, s.Paused})
	}
	p.w.mu.Lock()
	silent, alerts := p.w.farSilent, slices.Clone(p.w.alerts)
	p.w.mu.Unlock()
	if silent {
		checks = append(checks, check{false, "The device that blocks your ads did not answer, so lookups fail. Choose another one, or none, under Internet."})
	}
	d := p.w.dns
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.trouble != "" {
		checks = append(checks, check{false, d.trouble})
	}
	me, _ := s.Network.find(s.key())
	p.w.mu.Lock()
	alone := len(p.w.lines) == 0
	p.w.mu.Unlock()
	type tie struct {
		Key   string   `json:"key"`
		Name  string   `json:"name"`
		Share []string `json:"share"`
		Doors []Door   `json:"doors"`
	}
	links := []tie{}
	for _, l := range s.Links {
		links = append(links, tie{l.Key, l.Name, l.Share, l.Doors})
	}
	return map[string]any{"links": links, "alerts": alerts, "popups": !s.NoPopups, "files": !s.NoFiles, "inbox": p.w.inbox,
		"startup": startsUp(), "browsers": s.Trusted != "" && s.Trusted == thumb(s.CACert), "takeover": me.Backup && !s.Thumper && alone, "exit": s.Exit, "paused": s.Paused, "proxy": p.w.proxy, "resolver": s.Resolver, "ads": s.Ads,
		"offers": map[string]any{"exit": s.ExitOn, "filter": s.FilterOn, "upstream": s.Upstream},
		"asked":  d.asked, "blocked": d.blocked, "sites": len(d.sites), "recent": d.recent, "system": systemInfo(d.dir),
		"services": services, "name": s.Name, "key": s.key(), "thumper": s.Thumper, "reach": s.Reach, "port": p.w.port, "zone": zone,
		"network": n, "open": open, "pending": p.w.waiting(), "health": checks}
}

// health lists what works and, for anything that does not, what to do about it.
func health(s Settings, n *Network, home string) []check {
	if n == nil {
		return []check{{false, "This device is not in a network yet. Make it a Thumper, or join one."}}
	}
	me, _ := n.find(s.key())
	if !s.Thumper {
		if !me.Online && me.Backup {
			return []check{{false, "No Thumper answers. This device is an approved backup, so it can take over. See Devices."}}
		}
		if !me.Online {
			return []check{{false, "No connection to the Thumper. Check that it is on, and that this device has internet. Burrow keeps trying."}}
		}
		out := []check{}
		for _, m := range n.Members {
			if m.Thumper && m.Online {
				out = append(out, check{true, "The Thumper " + m.Name + " is running."})
			} else if m.Thumper {
				out = append(out, check{false, "The Thumper " + m.Name + " can't be reached. The other one keeps your network running."})
			}
		}
		return out
	}
	online := 0
	for _, m := range n.Members {
		if m.Online && m.Key != s.key() {
			online++
		}
	}
	out := []check{{true, fmt.Sprintf("This Thumper is running, with %d of %d other devices online.", online, len(n.Members)-1)}}
	spare := false
	for _, m := range n.Members {
		spare = spare || m.leads() && m.Key != s.key()
		if m.Thumper && m.Key != s.key() && m.Online {
			out = append(out, check{true, "In sync with the Thumper " + m.Name + "."})
		} else if m.Thumper && m.Key != s.key() {
			out = append(out, check{false, "The Thumper " + m.Name + " can't be reached. Both keep working, and changes are combined when it is back."})
		}
	}
	if !spare {
		out = append(out, check{false, "Nobody can take over from this Thumper. Choose a second Thumper or a backup under Devices."})
	}
	private := !slices.ContainsFunc(s.Reach, func(a string) bool {
		ap, err := netip.ParseAddrPort(a) // a web name is for reaching it from away
		return err != nil || !ap.Addr().IsPrivate() && !ap.Addr().IsLoopback() && !ap.Addr().IsLinkLocalUnicast()
	})
	switch {
	case home == "":
		out = append(out, check{false, "This device has no network connection."})
	case private && !slices.Contains(s.Reach, home):
		out = append(out, check{false, "This device's address is " + home + ", but devices look for it somewhere else. Use Update address in Settings."})
	default:
		out = append(out, check{true, "Devices look for this Thumper at its current address."})
	}
	if private {
		out = append(out, check{false, "Home network only. Devices that are away can't reach this Thumper yet."})
	}
	switch s.Backup {
	case "":
		out = append(out, check{false, "No recovery file yet. Without one, losing this device means setting up the network again."})
	case deviceList(s):
		out = append(out, check{true, "The recovery file has every device and service."})
	default:
		out = append(out, check{false, "Devices or services changed since the last recovery file. Make a new one and destroy the old one."})
	}
	return out
}
