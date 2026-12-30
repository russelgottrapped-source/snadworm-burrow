package main

import (
	"bufio"
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/http/httputil"
	"net/netip"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"time"
)

// A Soundworm lets the other devices use its internet, its ad blocking, or both.
// Apps on this device reach the chosen exit through a proxy that only answers this device. If the exit stops working,
// nothing goes out until the owner decides: Burrow never switches or falls back by itself.

const proxyPort = 47881

const (
	errBlocked = Problem("The shield holds. Ad blocking stopped this site. You can allow it under Internet.")
	errSite    = Problem("That site is lost in the storm. The exit works, but this site does not answer.")
	errPrivate = Problem("The stillsuit seals there. An exit only leads to the internet, not to anybody's home network.")
)

// ---------- the device that is a Soundworm ----------

var notPublic = func() (out []netip.Prefix) {
	for _, p := range []string{"0.0.0.0/8", "100.64.0.0/10", "192.0.0.0/24", "198.18.0.0/15", "240.0.0.0/4"} {
		out = append(out, netip.MustParsePrefix(p))
	}
	return
}()

// isPublic keeps exit users out of the home network, this device itself and other VPNs.
// shortcut: IPv4 only, because home devices often have public IPv6 addresses. Sites without IPv4 don't work.
func isPublic(a netip.Addr) bool {
	return a.Is4() && a.IsGlobalUnicast() && !a.IsPrivate() &&
		!slices.ContainsFunc(notPublic, func(p netip.Prefix) bool { return p.Contains(a) })
}

// setOffers is the owner's choice of what this device does for the others.
func (w *Worm) setOffers(exit, filter bool, upstream string) error {
	upstream = strings.TrimSpace(upstream)
	if upstream != "" {
		host, port, err := net.SplitHostPort(upstream)
		if n, bad := strconv.Atoi(port); err != nil || bad != nil || host == "" || n < 1 || n > 65535 {
			return Problem("That map leads nowhere. A SOCKS5 connection point looks like 127.0.0.1:9050.")
		}
	}
	var before string
	err := w.store.change(func(s *Settings) error {
		if s.Network == nil {
			return Problem("This worm rides alone. Join a network before becoming a Soundworm.")
		}
		if filter && s.Resolver != "" {
			return Problem("Two mirrors, no end. This device uses another Soundworm's ad blocking, so it can't block ads for others.")
		}
		before = s.Upstream
		s.ExitOn, s.FilterOn, s.Upstream = exit, filter, upstream
		return nil
	})
	if err != nil {
		return err
	}
	w.cutStrangers()
	w.mu.Lock()
	w.lastGood = time.Time{}
	if upstream != before { // nothing may keep using the old way out
		for c, u := range w.open {
			if u.offer == "exit" {
				go c.Close()
			}
		}
	}
	w.mu.Unlock()
	if w.store.get().Thumper {
		w.offered(w.key, w.offer("offer"))
		w.broadcast()
	} else {
		w.tellThumpers()
	}
	return nil
}

// offered is the Thumper hearing what a device does for the others.
func (w *Worm) offered(key string, m msg) {
	w.mu.Lock()
	w.down[key] = m.Names
	w.mu.Unlock()
	w.store.edit(func(s *Settings) error {
		if s.Network != nil && s.Thumper {
			for i := range s.Network.Members {
				o := &s.Network.Members[i]
				moved := o.leads() && goodReach(m.Reach) && !slices.Equal(o.Addrs, m.Reach)
				if o.Key != key || !moved && o.Exit == m.Exit && o.Filter == m.Filter {
					continue
				}
				o.Exit, o.Filter = m.Exit, m.Filter
				if moved {
					o.Addrs = m.Reach
				}
				return nil
			}
		}
		return errNothingNew
	})
}

// letOut connects a member to the internet from here.
func (w *Worm) letOut(c net.Conn, from Member, target string) {
	if !w.store.get().ExitOn {
		send(c, msg{Type: "no", Name: "off"})
		c.Close()
		return
	}
	if !w.track(c, use{key: from.Key, offer: "exit"}) {
		return
	}
	defer w.untrack(c)
	c.SetDeadline(time.Now().Add(60 * time.Second))
	out, why := w.outside(from.Name, target, w.store.get().Upstream, false)
	if why != "" {
		send(c, msg{Type: "no", Name: why})
		return
	}
	if send(c, msg{Type: "ok"}) != nil {
		out.Close()
		return
	}
	c.SetDeadline(time.Time{})
	join(c, out)
}

// outside connects to a site. Without a connection it says why: "blocked", "private", "site" if only this site fails,
// or "offline" if nothing gets out from here. home also allows the home network, for this device's own apps.
func (w *Worm) outside(who, target, upstream string, home bool) (net.Conn, string) {
	host, port, err := net.SplitHostPort(target)
	if n, bad := strconv.Atoi(port); err != nil || bad != nil || n < 1 || n > 65535 {
		return nil, "site"
	}
	host = strings.ToLower(strings.TrimSuffix(host, "."))
	ip, err := netip.ParseAddr(host)
	isName := err != nil
	if !isName {
		ip = ip.Unmap()
	}
	if !home && (isName && isHomeName(host) || !isName && !w.public(ip)) {
		return nil, "private"
	}
	if isName && !siteRule.MatchString(host) && !home {
		return nil, "site"
	}
	try := func(c net.Conn, err error) (net.Conn, string) {
		if err == nil {
			w.mu.Lock()
			w.lastGood = time.Now()
			w.mu.Unlock()
			return c, ""
		}
		if w.getsOut(upstream) {
			return nil, "site"
		}
		return nil, "offline"
	}
	if upstream != "" { // the name goes along unresolved, so a lookup can't give away where the traffic is going
		if isName {
			blocked := w.dns.isBlocked(host, w.store.get().Ads)
			w.dns.note(who, host, blocked)
			if blocked {
				return nil, "blocked"
			}
		}
		return try(viaSocks(upstream, host, port))
	}
	addrs := []netip.Addr{ip}
	if isName {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		if addrs, err = w.dns.resolver(who).LookupNetIP(ctx, "ip4", host+"."); err != nil {
			var missing *net.DNSError
			if errors.As(err, &missing) && missing.IsNotFound {
				return nil, "site"
			}
			return try(nil, err)
		}
	}
	var last error
	for _, a := range addrs[:min(len(addrs), 3)] {
		a = a.Unmap()
		if a.IsUnspecified() {
			return nil, "blocked"
		}
		if !home && !w.public(a) {
			return nil, "private"
		}
		c, err := net.DialTimeout("tcp", netip.AddrPortFrom(a, mustPort(port)).String(), 6*time.Second)
		if err == nil {
			return try(c, nil)
		}
		last = err
	}
	return try(nil, last)
}

func mustPort(port string) uint16 { n, _ := strconv.Atoi(port); return uint16(n) }

func isHomeName(host string) bool {
	return !strings.Contains(host, ".") || slices.ContainsFunc([]string{".local", ".localhost", ".lan", ".internal", ".home.arpa", ".scales"},
		func(end string) bool { return strings.HasSuffix(host, end) })
}

// getsOut tells whether anything at all gets out this way, to tell a dead exit from a dead site.
func (w *Worm) getsOut(upstream string) bool {
	w.mu.Lock()
	recent := time.Since(w.lastGood) < 10*time.Second
	w.mu.Unlock()
	if recent {
		return true
	}
	works := make(chan bool, len(w.probes))
	for _, p := range w.probes {
		go func() {
			var c net.Conn
			var err error
			if upstream != "" {
				host, port, _ := net.SplitHostPort(p)
				c, err = viaSocks(upstream, host, port)
			} else {
				c, err = net.DialTimeout("tcp", p, 5*time.Second)
			}
			if err == nil {
				c.Close()
			}
			works <- err == nil
		}()
	}
	for range w.probes {
		if <-works {
			w.mu.Lock()
			w.lastGood = time.Now()
			w.mu.Unlock()
			return true
		}
	}
	return false
}

// viaSocks connects through a SOCKS5 connection point, such as the ones Tor and many VPN programs offer.
func viaSocks(point, host, port string) (net.Conn, error) {
	c, err := net.DialTimeout("tcp", point, 5*time.Second)
	if err != nil {
		return nil, err
	}
	c.SetDeadline(time.Now().Add(25 * time.Second)) // building a path through Tor takes a while
	ask := []byte{5, 1, 0}
	if ip, err := netip.ParseAddr(host); err == nil && ip.Is4() {
		ask = append(append(ask, 1), ip.AsSlice()...)
	} else if err == nil {
		ask = append(append(ask, 4), ip.AsSlice()...)
	} else if len(host) < 256 {
		ask = append(append(ask, 3, byte(len(host))), host...)
	}
	ask = binary.BigEndian.AppendUint16(ask, mustPort(port))
	err = func() error {
		var head [4]byte
		if _, err := c.Write([]byte{5, 1, 0}); err != nil { // version 5, one way to sign in: none
			return err
		}
		if _, err := io.ReadFull(c, head[:2]); err != nil {
			return err
		}
		if head[0] != 5 || head[1] != 0 {
			return errors.New("not a SOCKS5 connection point without a password")
		}
		if _, err := c.Write(ask); err != nil {
			return err
		}
		if _, err := io.ReadFull(c, head[:]); err != nil {
			return err
		}
		if head[0] != 5 || head[1] != 0 {
			return fmt.Errorf("refused with code %d", head[1])
		}
		rest := map[byte]int{1: 4 + 2, 4: 16 + 2}[head[3]] // the address it uses, which we don't need
		if head[3] == 3 {
			if _, err := io.ReadFull(c, head[:1]); err != nil {
				return err
			}
			rest = int(head[0]) + 2
		}
		_, err := io.CopyN(io.Discard, c, int64(rest))
		return err
	}()
	if err != nil {
		c.Close()
		return nil, err
	}
	c.SetDeadline(time.Time{})
	return c, nil
}

// ---------- the device that uses an exit ----------

// setExit chooses a Soundworm, switches to another, tries the same one again, or with "" turns the exit off.
func (w *Worm) setExit(key string) error {
	err := w.store.change(func(s *Settings) error {
		if key != "" {
			m, ok := s.Network.find(key)
			if !ok || !m.Exit || key == w.key {
				return Problem("No Soundworm there. That device does not share its internet.")
			}
		}
		s.Exit, s.Paused = key, ""
		return nil
	})
	if err != nil {
		return err
	}
	w.cutOutgoing()
	if key == "" {
		return nil
	}
	c, err := w.goOut(w.probes[0]) // find out now rather than at the first website
	if errors.Is(err, errSite) {
		return nil
	}
	if err != nil {
		return err
	}
	c.Close()
	return nil
}

func (w *Worm) cutOutgoing() {
	w.mu.Lock()
	defer w.mu.Unlock()
	for c := range w.outgoing {
		go c.Close()
	}
}

// pauseExit stops everything until the owner decides. Only the first of many failures at once gets to ask.
func (w *Worm) pauseExit(key, why string) {
	err := w.store.change(func(s *Settings) error {
		if s.Exit != key || s.Paused != "" {
			return errors.New("already decided")
		}
		s.Paused = why
		return nil
	})
	if err == nil {
		w.cutOutgoing()
		if w.alert != nil {
			w.alert(why)
		}
	}
}

// line is a connection through the exit, forgotten when it closes.
type line struct {
	net.Conn
	w *Worm
}

func (l line) Close() error {
	l.w.mu.Lock()
	delete(l.w.outgoing, l.Conn)
	l.w.mu.Unlock()
	return l.Conn.Close()
}

func (l line) CloseWrite() error { return l.Conn.(interface{ CloseWrite() error }).CloseWrite() }

// goOut connects one of this device's apps to a site, the way the owner chose.
func (w *Worm) goOut(target string) (net.Conn, error) {
	host, _, err := net.SplitHostPort(target)
	if err != nil {
		return nil, errSite
	}
	if isService(w.store.get().Network, w.asked(host)) && w.web != "" {
		return net.DialTimeout("tcp", w.web, 5*time.Second)
	}
	s := w.store.get()
	if s.Paused != "" {
		return nil, Problem(s.Paused)
	}
	var c net.Conn
	if s.Exit == "" {
		out, why := w.outside(s.Name, target, "", true)
		if why == "blocked" {
			return nil, errBlocked
		} else if why != "" {
			return nil, errSite
		}
		c = out
	} else {
		if err := w.mayVisit(strings.ToLower(strings.TrimSuffix(host, ".")), s); err != nil {
			return nil, err
		}
		for try := 0; ; try++ {
			c, err = w.request(context.Background(), s.Exit, msg{Type: "exit", Name: target}, 60*time.Second)
			var why refused
			if errors.As(err, &why) {
				switch why {
				case "blocked":
					return nil, errBlocked
				case "private":
					return nil, errPrivate
				case "site":
					return nil, errSite
				}
			}
			if err == nil {
				break
			}
			if now := w.store.get(); now.Exit != s.Exit || now.Paused != "" {
				return nil, Problem("The wind has turned. The exit was changed, so try again.")
			}
			if try == 0 && why != "off" { // a short hiccup on the same exit is not worth a question
				time.Sleep(time.Second)
				continue
			}
			name := "Your exit"
			if m, ok := s.Network.find(s.Exit); ok {
				name = m.Name
			}
			text := name + " can't be reached."
			switch why {
			case "off":
				text = name + " stopped sharing its internet."
			case "offline":
				text = name + " has no working internet, or its SOCKS5 connection point stopped."
			}
			w.pauseExit(s.Exit, "The Soundworm has gone silent. "+text+" Nothing goes out until you decide.")
			return nil, Problem("The Soundworm has gone silent. " + text + " Open Burrow to decide what to do.")
		}
	}
	w.mu.Lock()
	w.outgoing[c] = struct{}{}
	w.mu.Unlock()
	l := line{c, w}
	if now := w.store.get(); now.Exit != s.Exit || now.Paused != "" { // changed while we were connecting
		l.Close()
		return nil, Problem("The wind has turned. The exit was changed, so try again.")
	}
	return l, nil
}

// early gives back what an app sent before it had an answer.
type early struct {
	net.Conn
	r *bufio.Reader
}

func (e early) Read(p []byte) (int, error) { return e.r.Read(p) }
func (e early) CloseWrite() error          { return e.Conn.(interface{ CloseWrite() error }).CloseWrite() }

// serveProxy is the HTTP proxy for this device's own apps.
func (w *Worm) serveProxy(l net.Listener) {
	refuse := func(out http.ResponseWriter, _ *http.Request, err error) {
		text := errSite
		errors.As(err, &text)
		http.Error(out, string(text), http.StatusBadGateway)
	}
	plain := &httputil.ReverseProxy{
		Rewrite: func(*httputil.ProxyRequest) {},
		// No connection is kept for later, so nothing can still use an exit that was changed or paused.
		Transport: &http.Transport{DisableCompression: true, DisableKeepAlives: true,
			DialContext: func(_ context.Context, _, addr string) (net.Conn, error) { return w.goOut(addr) }},
		ErrorHandler: refuse, ErrorLog: log.New(io.Discard, "", 0),
	}
	s := &http.Server{ReadHeaderTimeout: 10 * time.Second, IdleTimeout: 2 * time.Minute, ErrorLog: log.New(io.Discard, "", 0),
		Handler: http.HandlerFunc(func(out http.ResponseWriter, r *http.Request) {
			if r.URL.Host == "" && r.URL.Path == "/burrow.pac" { // tells this PC's own browsers to bring us only our own addresses
				if n := w.store.get().Network; n != nil {
					out.Header().Set("Content-Type", "application/x-ns-proxy-autoconfig")
					fmt.Fprintf(out, `function FindProxyForURL(url, host) { return dnsDomainIs(host, ".%s") ? "PROXY %s" : "DIRECT" }`, n.zone(), w.proxy)
					return
				}
			}
			if r.Method != http.MethodConnect {
				if r.URL.Scheme != "http" || r.URL.Host == "" {
					http.Error(out, "This is Burrow's connection point for apps, not a website.", http.StatusBadRequest)
					return
				}
				plain.ServeHTTP(out, r)
				return
			}
			site, err := w.goOut(r.Host)
			if err != nil {
				refuse(out, r, err)
				return
			}
			app, sent, err := http.NewResponseController(out).Hijack()
			if err != nil {
				site.Close()
				return
			}
			app.SetDeadline(time.Time{})
			if _, err := io.WriteString(app, "HTTP/1.1 200 Connection established\r\n\r\n"); err != nil {
				app.Close()
				site.Close()
				return
			}
			join(early{app, sent.Reader}, site)
		})}
	s.Serve(l)
}

// browse opens a browser window that only uses the exit. Its profile is separate from the owner's own browser.
func (w *Worm) browse() error {
	if w.proxy == "" {
		return Problem("The tunnel is blocked. Another program uses Burrow's connection point for apps, see Health.")
	}
	profile := filepath.Join(filepath.Dir(w.store.path), "exit-browser")
	if err := os.MkdirAll(filepath.Join(profile, "Default"), 0o700); err != nil {
		return err
	}
	// Video calls would otherwise send traffic around the proxy.
	settings := filepath.Join(profile, "Default", "Preferences")
	if _, err := os.Stat(settings); errors.Is(err, os.ErrNotExist) {
		if err := os.WriteFile(settings, []byte(`{"webrtc":{"ip_handling_policy":"disable_non_proxied_udp"}}`), 0o600); err != nil {
			return err
		}
	}
	args := []string{"--user-data-dir=" + profile, "--no-first-run", "--no-default-browser-check", "--proxy-server=http://" + w.proxy,
		"--disable-features=MediaRouter,DialMediaRouteProvider,CastMediaRouteProvider"} // casting talks to screens around the proxy
	if ca, _, err := w.authority(); err == nil {
		args = append(args, trustFlag(ca))
	}
	return appWindow(append(args, "--new-window")...)
}

// ---------- lookups through a Soundworm ----------

// setResolver chooses the Soundworm that does this device's lookups and blocks ads, or "" for this device itself.
func (w *Worm) setResolver(key string) error {
	err := w.store.change(func(s *Settings) error {
		if key != "" {
			if m, ok := s.Network.find(key); !ok || !m.Filter || key == w.key {
				return Problem("No Soundworm there. That device does not block ads for others.")
			}
			if s.FilterOn {
				return Problem("Two mirrors, no end. This device blocks ads for others, so it can't use another one for that.")
			}
		}
		s.Resolver = key
		return nil
	})
	if err == nil {
		w.mu.Lock()
		for _, c := range w.far {
			go c.Close()
		}
		w.far, w.farSilent = nil, false
		w.mu.Unlock()
		w.dns.mu.Lock()
		clear(w.dns.cache)
		w.dns.mu.Unlock()
	}
	return err
}

func (w *Worm) lookUpFor(c net.Conn, from Member) {
	if !w.track(c, use{key: from.Key, offer: "dns"}) {
		return
	}
	defer w.untrack(c)
	if send(c, msg{Type: "ok"}) == nil {
		w.dns.serveLine(c, from.Name, 2*time.Minute)
	}
}

// mayVisit asks our own ad blocking, and that of the chosen Soundworm, which can be another device than the exit.
func (w *Worm) mayVisit(site string, s Settings) error {
	if w.dns.isBlocked(site, s.Ads) {
		return errBlocked
	}
	if s.Resolver == "" || s.Resolver == s.Exit || !siteRule.MatchString(site) { // an exit applies its own blocking
		return nil
	}
	packet := []byte{0, 0, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0}
	for _, label := range strings.Split(site, ".") {
		packet = append(append(packet, byte(len(label))), label...)
	}
	packet = append(binary.BigEndian.AppendUint16(append(packet, 0), typeBlocked), 0, 1)
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	out, err := w.lookup(ctx, packet)
	if err != nil || len(out) < 12 {
		return Problem("The shield has gone quiet. The device that blocks your ads can't be reached. Choose another one, or none, under Internet.")
	}
	if out[3]&15 == noSuchName {
		return errBlocked
	}
	return nil
}

// lookup sends a question onwards. If the chosen Soundworm fails, so does the lookup: it never asks anybody else.
func (w *Worm) lookup(ctx context.Context, packet []byte) ([]byte, error) {
	key := w.store.get().Resolver
	if key == "" {
		return w.dns.askUpstream(ctx, packet)
	}
	out, err := w.lookupAt(ctx, key, packet)
	w.mu.Lock()
	w.farSilent = err != nil
	w.mu.Unlock()
	return out, err
}

func (w *Worm) lookupAt(ctx context.Context, key string, packet []byte) ([]byte, error) {
	for {
		var c net.Conn
		var err error
		w.mu.Lock()
		if n := len(w.far); n > 0 {
			c, w.far = w.far[n-1], w.far[:n-1]
		}
		w.mu.Unlock()
		reused := c != nil
		if !reused {
			if c, err = w.request(ctx, key, msg{Type: "dns"}, 6*time.Second); err != nil {
				return nil, err
			}
		}
		out, err := exchange(ctx, c, packet)
		if err != nil {
			c.Close()
			if reused && ctx.Err() == nil {
				continue // it was closed while idle, so try a new one
			}
			return nil, err
		}
		w.mu.Lock()
		keep := len(w.far) < 4 && w.store.get().Resolver == key
		if keep {
			w.far = append(w.far, c)
		}
		w.mu.Unlock()
		if !keep {
			c.Close()
		}
		return out, nil
	}
}
