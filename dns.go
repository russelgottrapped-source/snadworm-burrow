package main

import (
	"bufio"
	"bytes"
	"context"
	"crypto/tls"
	"encoding/binary"
	"encoding/hex"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"sync"
	"time"
)

const listSource = "https://raw.githubusercontent.com/StevenBlack/hosts/master/"

var blockLists = map[string]string{
	"ads":      listSource + "hosts",
	"adult":    listSource + "alternates/porn-only/hosts",
	"gambling": listSource + "alternates/gambling-only/hosts",
}

var siteRule = regexp.MustCompile(`^([a-z0-9_]([a-z0-9_-]{0,61}[a-z0-9_])?\.)+[a-z0-9-]{2,63}$`)

// Asked over TLS, so the internet provider can't read the lookups.
var upstreams = []struct{ address, name string }{{"9.9.9.9:853", "dns.quad9.net"}, {"1.1.1.1:853", "cloudflare-dns.com"}}

const (
	typeA, typeAAAA                    = 1, 28
	answerOK, answerFailed, noSuchName = 0, 2, 3
	// Burrow's own question, from the range for private use: is this site blocked? It is never sent onwards,
	// so a site visited through an exit is not looked up anywhere else.
	typeBlocked = 65300
)

// Every address in our own network leads to this device's own Burrow, which knows where to go from there.
var selfAddr = netip.MustParseAddr("127.0.0.77")

// Lookup is one line in the live view.
type Lookup struct {
	Who     string `json:"who"`
	Site    string `json:"site"`
	Blocked bool   `json:"blocked"`
}

type kept struct {
	until  time.Time
	answer []byte
}

type DNS struct {
	store *Store
	dir   string
	// ask sends a question onwards: to askUpstream, or to the Soundworm that does our lookups.
	ask func(context.Context, []byte) ([]byte, error)

	mu      sync.Mutex
	sites   map[string]struct{}
	allow   map[string]struct{} // @@ exception rules from lists, which un-block a site
	cache   map[string]kept
	idle    []net.Conn
	asked   int
	blocked int
	recent  []Lookup // in memory only, so no browsing history is stored
	trouble string   // what is wrong with the blocklists
}

func newDNS(store *Store, dir string) *DNS {
	d := &DNS{store: store, dir: dir, cache: map[string]kept{}}
	d.ask = d.askUpstream
	return d
}

// ---------- blocklists ----------

// listFile is where a list is kept. Lists of your own are links, so their file is named after a fingerprint.
func (d *DNS) listFile(name string) string {
	if _, known := blockLists[name]; !known {
		name = hex.EncodeToString(digest([]byte(name))[:12])
	}
	return filepath.Join(d.dir, "list-"+name+".txt")
}

// listLink is where a list comes from. A link to a file's page on GitHub becomes one to the file itself.
func listLink(name string) string {
	if link, known := blockLists[name]; known {
		return link
	}
	if rest, ok := strings.CutPrefix(name, "https://github.com/"); ok {
		if parts := strings.SplitN(rest, "/", 4); len(parts) == 4 && (parts[2] == "blob" || parts[2] == "raw") {
			return "https://raw.githubusercontent.com/" + parts[0] + "/" + parts[1] + "/" + parts[3]
		}
	}
	return name
}

// readList understands hosts lines ("0.0.0.0 site"), AdGuard-style rules (||site^, @@||site^ to allow,
// *.site and .site) and one site per line. allow is set for an exception rule that un-blocks a site.
func readList(r io.Reader, found func(site string, allow bool)) {
	for lines := bufio.NewScanner(r); lines.Scan(); {
		line := strings.TrimSpace(lines.Text())
		if line == "" || line[0] == '#' || line[0] == '!' { // blank or a comment
			continue
		}
		text, _, _ := strings.Cut(line, "#")
		words := strings.Fields(strings.ToLower(text))
		if len(words) == 2 && (words[0] == "0.0.0.0" || words[0] == "127.0.0.1") {
			words = words[1:]
		}
		if len(words) != 1 {
			continue
		}
		if site, allow, ok := ruleSite(words[0]); ok {
			found(site, allow)
		}
	}
}

// ruleSite reads a plain domain out of an AdGuard-style rule. allow is set for an @@ exception. ok is false
// for an IP, an empty name, or a rule with options, a path or a mid-name wildcard that plain DNS can't honour.
func ruleSite(rule string) (site string, allow, ok bool) {
	rule, allow = strings.CutPrefix(rule, "@@")
	if strings.ContainsAny(rule, "$/?*") && !strings.HasPrefix(rule, "*.") {
		return "", false, false
	}
	rule = strings.TrimPrefix(rule, "||")
	rule = strings.TrimSuffix(rule, "^")
	rule = strings.TrimPrefix(rule, "*.")
	rule = strings.TrimPrefix(rule, ".")
	if _, err := netip.ParseAddr(rule); err == nil || !siteRule.MatchString(rule) {
		return "", false, false
	}
	return rule, allow, true
}

func (d *DNS) readLists() {
	sites, allow := map[string]struct{}{}, map[string]struct{}{}
	for _, name := range d.store.get().Ads.Lists {
		file, err := os.Open(d.listFile(name))
		if err != nil {
			continue // not downloaded yet
		}
		readList(file, func(site string, ex bool) {
			if ex {
				allow[site] = struct{}{}
			} else {
				sites[site] = struct{}{}
			}
		})
		file.Close()
	}
	d.mu.Lock()
	d.sites, d.allow = sites, allow
	d.mu.Unlock()
}

// fetchLists downloads chosen lists that are missing or a week old. One bad list does not stop the others.
func (d *DNS) fetchLists() error {
	client := http.Client{Timeout: 45 * time.Second}
	var trouble error
	for _, name := range d.store.get().Ads.Lists {
		if info, err := os.Stat(d.listFile(name)); err == nil && time.Since(info.ModTime()) < 7*24*time.Hour {
			continue
		}
		r, err := client.Get(listLink(name))
		if err != nil {
			trouble = Problem(fmt.Sprintf("The spice convoy never arrived. The blocklist %s could not be downloaded. Details: %v", name, err))
			continue
		}
		text, err := io.ReadAll(io.LimitReader(r.Body, 50_000_000))
		r.Body.Close()
		count := 0
		readList(bytes.NewReader(text), func(string, bool) { count++ })
		if err != nil || r.StatusCode != 200 || count == 0 {
			trouble = Problem(fmt.Sprintf("Bad spice. No sites were found in the blocklist %s, so it is not used.", name))
			continue
		}
		if err := writeSafely(d.listFile(name), text); err != nil {
			trouble = err
		}
	}
	d.readLists()
	d.mu.Lock()
	d.trouble = ""
	if trouble != nil {
		d.trouble = trouble.Error()
	}
	d.mu.Unlock()
	return trouble
}

// keepLists refreshes the lists while Burrow runs.
func (d *DNS) keepLists(ctx context.Context) {
	d.readLists()
	for ctx.Err() == nil {
		d.fetchLists()
		select {
		case <-ctx.Done():
		case <-time.After(6 * time.Hour):
		}
	}
}

// setAds saves the owner's choices. The lists are downloaded afterwards, because that can take a while.
func (d *DNS) setAds(a Ads) error {
	if len(a.Lists) > 20 {
		return Problem("Too much spice for one harvester. Use at most 20 blocklists.")
	}
	for i, name := range a.Lists {
		name = strings.TrimSpace(name)
		a.Lists[i] = name
		u, err := url.Parse(name)
		if _, known := blockLists[name]; !known && (err != nil || u.Scheme != "https" || u.Host == "") {
			return Problem("That map leads nowhere. A blocklist has to be a link that starts with https://")
		}
	}
	for _, sites := range [][]string{a.Allow, a.Block} {
		for i, raw := range sites {
			site := strings.ToLower(strings.TrimSpace(raw))
			site = strings.TrimPrefix(strings.TrimPrefix(site, "https://"), "http://")
			site, _, _ = strings.Cut(site, "/")
			host, _, ok := ruleSite(site)
			if !ok {
				return Problem("Only sand under that name. Write sites like example.com or a rule like ||ads.example.com^, one per line.")
			}
			sites[i] = host
		}
	}
	return d.store.change(func(s *Settings) error { s.Ads = a; return nil })
}

func (d *DNS) isBlocked(site string, ads Ads) bool {
	if !ads.On {
		return false
	}
	d.mu.Lock()
	defer d.mu.Unlock()
	found := false
	// A rule for a site covers everything below it. An allow rule — your own, or an @@ exception in a
	// list — always wins, as in AdGuard.
	for level := site; strings.Contains(level, "."); _, level, _ = strings.Cut(level, ".") {
		if _, ok := d.allow[level]; ok || slices.Contains(ads.Allow, level) {
			return false
		}
		_, listed := d.sites[level]
		found = found || listed || slices.Contains(ads.Block, level)
	}
	return found
}

func (d *DNS) note(who, site string, blocked bool) {
	d.mu.Lock()
	defer d.mu.Unlock()
	entry := Lookup{who, site, blocked}
	d.asked++
	if blocked {
		d.blocked++
	}
	d.recent = slices.DeleteFunc(d.recent, func(l Lookup) bool { return l == entry })
	d.recent = append([]Lookup{entry}, d.recent[:min(len(d.recent), 39)]...)
}

// ---------- answering ----------

// question reads what was asked: the site, the record type, and where the question ends in the packet.
func question(p []byte) (site string, kind uint16, end int, ok bool) {
	// Exactly one plain question. Everything here comes from the network, so every length is checked.
	if len(p) < 17 || p[2]&0xF8 != 0 || p[4] != 0 || p[5] != 1 {
		return
	}
	var labels []string
	at := 12
	for p[at] != 0 {
		size := int(p[at])
		if size > 63 || at+size+5 >= len(p) {
			return
		}
		labels = append(labels, strings.ToLower(string(p[at+1:at+1+size])))
		at += size + 1
	}
	return strings.Join(labels, "."), binary.BigEndian.Uint16(p[at+1:]), at + 5, true
}

// reply answers the question that ends at end. An address of the wrong kind means: the name exists, without one.
func reply(p []byte, end int, code byte, addr netip.Addr) []byte {
	kind := binary.BigEndian.Uint16(p[end-4:])
	out := append([]byte{p[0], p[1], 0x80 | p[2]&1, 0x80 | code, 0, 1, 0, 0, 0, 0, 0, 0}, p[12:end]...)
	if addr.Is4() && kind == typeA || addr.Is6() && kind == typeAAAA {
		out[7] = 1
		out = append(out, 0xC0, 12) // the name asked for
		out = binary.BigEndian.AppendUint16(out, kind)
		out = append(out, 0, 1, 0, 0, 0, 60, 0, byte(addr.BitLen()/8))
		out = append(out, addr.AsSlice()...)
	}
	return out
}

// ownName tells whether a name belongs to our network, and whether anything there has it.
func ownName(n *Network, site string) (exists, ours bool) {
	if site != "scales" && !strings.HasSuffix(site, ".scales") {
		return false, false
	}
	if n == nil {
		return false, true
	}
	name, inside := strings.CutSuffix(site, "."+n.zone())
	return inside && isService(n, name), true
}

// answer returns nil for anything that is not a plain question.
func (d *DNS) answer(ctx context.Context, packet []byte, who string) []byte {
	site, kind, end, ok := question(packet)
	if !ok {
		return nil
	}
	s := d.store.get()
	if exists, ours := ownName(s.Network, site); ours {
		if !exists {
			return reply(packet, end, noSuchName, netip.Addr{})
		}
		return reply(packet, end, answerOK, selfAddr)
	}
	if site == "use-application-dns.net" { // tells Firefox to use this DNS instead of its own
		return reply(packet, end, noSuchName, netip.Addr{})
	}
	blocked := d.isBlocked(site, s.Ads)
	d.note(who, site, blocked)
	if kind == typeBlocked {
		if blocked {
			return reply(packet, end, noSuchName, netip.Addr{})
		}
		return reply(packet, end, answerOK, netip.Addr{})
	}
	if blocked {
		nowhere := netip.IPv4Unspecified()
		if kind == typeAAAA {
			nowhere = netip.IPv6Unspecified()
		}
		return reply(packet, end, answerOK, nowhere)
	}
	// shortcut: every answer is kept 30 seconds whatever its own limit says, read the real one if a site needs it shorter
	d.mu.Lock()
	old, ok := d.cache[string(packet[2:])]
	d.mu.Unlock()
	if ok && time.Now().Before(old.until) {
		return append(bytes.Clone(packet[:2]), old.answer[2:]...)
	}
	ctx, cancel := context.WithTimeout(ctx, 8*time.Second)
	defer cancel()
	out, err := d.ask(ctx, packet)
	if err != nil || len(out) < 12 || !bytes.Equal(out[:2], packet[:2]) {
		return reply(packet, end, answerFailed, netip.Addr{})
	}
	if code := out[3] & 15; code == answerOK || code == noSuchName {
		d.mu.Lock()
		if len(d.cache) > 5000 {
			clear(d.cache)
		}
		d.cache[string(packet[2:])] = kept{time.Now().Add(30 * time.Second), out}
		d.mu.Unlock()
	}
	return out
}

// ---------- asking onwards ----------

// exchange sends one question over a connection that puts the length in front, as DNS over TCP and TLS do.
func exchange(ctx context.Context, c net.Conn, packet []byte) ([]byte, error) {
	if until, ok := ctx.Deadline(); ok {
		c.SetDeadline(until)
	}
	if _, err := c.Write(append(binary.BigEndian.AppendUint16(nil, uint16(len(packet))), packet...)); err != nil {
		return nil, err
	}
	return readPacket(c)
}

func readPacket(r io.Reader) ([]byte, error) {
	var size [2]byte
	if _, err := io.ReadFull(r, size[:]); err != nil {
		return nil, err
	}
	out := make([]byte, binary.BigEndian.Uint16(size[:]))
	_, err := io.ReadFull(r, out)
	return out, err
}

func (d *DNS) askUpstream(ctx context.Context, packet []byte) ([]byte, error) {
	d.mu.Lock()
	var c net.Conn
	if n := len(d.idle); n > 0 {
		c, d.idle = d.idle[n-1], d.idle[:n-1]
	}
	d.mu.Unlock()
	var last error
	for i := -1; i < len(upstreams); i++ { // an open connection first
		if i >= 0 {
			up := upstreams[i]
			dialer := tls.Dialer{NetDialer: &net.Dialer{Timeout: 3 * time.Second}, Config: &tls.Config{ServerName: up.name}}
			if c, last = dialer.DialContext(ctx, "tcp", up.address); last != nil {
				continue
			}
		} else if c == nil {
			continue
		}
		try, cancel := context.WithTimeout(ctx, 3*time.Second)
		out, err := exchange(try, c, packet)
		cancel()
		if err != nil {
			c.Close()
			last = err
			continue
		}
		d.mu.Lock()
		if len(d.idle) < 8 {
			d.idle, c = append(d.idle, c), nil
		}
		d.mu.Unlock()
		if c != nil {
			c.Close()
		}
		return out, nil
	}
	return nil, last
}

// ---------- listening ----------

// serveUDP answers until the socket is closed. who names the sender, or returns "" to ignore it.
func (d *DNS) serveUDP(conn net.PacketConn, who func(netip.Addr) string) {
	busy := make(chan struct{}, 300)
	buf := make([]byte, 4096)
	for {
		n, from, err := conn.ReadFrom(buf)
		if err != nil {
			if ne, ok := err.(net.Error); ok && (ne.Timeout() || isReset(err)) {
				continue
			}
			return
		}
		name := who(addrOf(from))
		if name == "" {
			continue
		}
		packet := bytes.Clone(buf[:n])
		select {
		case busy <- struct{}{}:
		default:
			continue // flooded: drop it, the device asks again
		}
		go func() {
			defer func() { <-busy }()
			out := d.answer(context.Background(), packet, name)
			if len(out) > 1232 { // too big for one packet: tell the device to ask again over TCP
				_, _, end, _ := question(packet)
				out = reply(packet, end, answerOK, netip.Addr{})
				out[2] |= 2
			}
			if out != nil {
				conn.WriteTo(out, from)
			}
		}()
	}
}

func (d *DNS) serveTCP(l net.Listener, who func(netip.Addr) string) {
	for {
		c, err := l.Accept()
		if err != nil {
			return
		}
		go func() {
			defer c.Close()
			if name := who(addrOf(c.RemoteAddr())); name != "" {
				d.serveLine(c, name, 15*time.Second)
			}
		}()
	}
}

// serveLine answers one question after another until the other side is quiet for too long.
func (d *DNS) serveLine(c net.Conn, name string, quiet time.Duration) {
	for {
		c.SetDeadline(time.Now().Add(quiet))
		packet, err := readPacket(c)
		if err != nil {
			return
		}
		out := d.answer(context.Background(), packet, name)
		if out == nil {
			return
		}
		if _, err := c.Write(append(binary.BigEndian.AppendUint16(nil, uint16(len(out))), out...)); err != nil {
			return
		}
	}
}

// resolver looks names up through d, for connections that Burrow makes itself.
func (d *DNS) resolver(who string) *net.Resolver {
	return &net.Resolver{PreferGo: true, Dial: func(context.Context, string, string) (net.Conn, error) {
		mine, theirs := net.Pipe()
		go func() {
			defer theirs.Close()
			d.serveLine(theirs, who, 15*time.Second)
		}()
		return mine, nil
	}}
}

func addrOf(a net.Addr) netip.Addr {
	ap, _ := netip.ParseAddrPort(a.String())
	return ap.Addr().Unmap()
}

// isReset is what Windows reports on a UDP socket when an earlier answer could not be delivered. The socket still works.
func isReset(err error) bool { return strings.Contains(err.Error(), "forcibly closed") }
