package main

import (
	"bufio"
	"bytes"
	"context"
	"flag"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"os"
	"os/signal"
	"path/filepath"
	"slices"
	"strings"
	"time"
)

var (
	loginName string // Linux: whose password opens the page, or "" for whoever runs Burrow
	asLogin   bool   // Linux: install to run as that person
)

// The same things as in the app window, for a device without one.
const help = `Commands:
  thumper        make this device a Thumper
  open / close   connection mode: let new devices ask to join
  join ADDRESS   ask a Thumper to let this device in
  yes / no       answer when a code is on screen
  list           who is in the network
  hello NAME     test the connection to a device
  remove NAME    take a device out of the network
  services       the apps this device can open
  exit NAME      use that Soundworm's internet, or: exit off
  role NAME thumper CODE   make a device a Thumper, a backup, or with none an ordinary device
  takeover       on an approved backup: become the Thumper while none answers
  share on       let the others use this device's internet, or: share off
  quit`

func main() {
	host, _ := os.Hostname()
	base, _ := os.UserConfigDir()
	name := flag.String("name", host, "this device's name, used the first time")
	dir := flag.String("data", filepath.Join(base, "Burrow"), "folder for the settings and this device's key")
	listen := flag.String("listen", fmt.Sprintf(":%d", wormPort), "where other Burrows can connect")
	reach := flag.String("reach", "", "a Thumper's addresses for other devices, with commas between them")
	page := flag.String("page", fmt.Sprintf("127.0.0.1:%d", pagePort), "where the app window finds Burrow, on this PC only")
	web := flag.String("web", "127.0.0.77:443", "where this device's own browsers find the services")
	proxy := flag.String("proxy", fmt.Sprintf("127.0.0.1:%d", proxyPort), "where this device's own apps find the exit")
	dns := flag.String("dns", "127.0.0.77:53", "where this device's own apps can look up sites without ads")
	window := flag.Bool("window", true, "open the app window")
	home, _ := os.UserHomeDir()
	inbox := flag.String("inbox", filepath.Join(home, "Downloads", "Burrow"), "folder for files from other devices")
	attached := flag.Bool("attached", false, "stop when the program that started Burrow does")
	installs := flag.Bool("install", false, "install Burrow on this computer, starting with it")
	uninstalls := flag.Bool("uninstall", false, "undo that, and keep the settings")
	flag.StringVar(&loginName, "login", "", "Linux: whose password opens the page")
	flag.BoolVar(&asLogin, "podman", false, "Linux, with -install: run as that person, so the Podman page shows their containers")
	flag.Parse()
	if *installs || *uninstalls {
		work := install
		if *uninstalls {
			work = uninstall
		}
		text, err := work()
		if err != nil {
			fmt.Fprintln(os.Stderr, err)
			complain(err.Error())
			os.Exit(1)
		}
		fmt.Println(text)
		return
	}
	prepare()
	lines := make(chan string)
	go func() {
		for in := bufio.NewScanner(os.Stdin); in.Scan(); {
			lines <- in.Text()
		}
		if *attached {
			lines <- "quit"
		}
		// Without a keyboard it keeps running, as a Thumper in the background should.
	}()
	for again := true; again; *window = false {
		var err error
		if again, err = run(*name, *dir, *listen, *reach, *page, *web, *proxy, *dns, *inbox, *window, lines); err != nil {
			fmt.Fprintln(os.Stderr, err)
			if *window {
				complain(err.Error())
			}
			os.Exit(1)
		}
	}
}

// run is Burrow from start to stop. It returns true to start again with restored settings.
func run(name, dir, listen, reach, page, web, proxy, dns, inbox string, window bool, lines <-chan string) (bool, error) {
	if ap, err := netip.ParseAddrPort(page); err != nil || !ap.Addr().IsLoopback() {
		return false, Problem("The page may only answer this PC. Use an address that starts with 127.")
	}
	inside, err := net.Listen("tcp", page)
	if err != nil {
		if window && isBurrow(page) {
			return false, openWindow("http://" + page)
		}
		return false, Problem(fmt.Sprintf("The worm can't surface. Another program may be using the same port. Details: %v", err))
	}
	defer inside.Close()
	store, err := openStore(dir, name)
	if err != nil {
		return false, err
	}
	if sp := store.get().Port; sp != 0 { // the owner can set this in the app; it takes effect on the next start
		host, _, _ := net.SplitHostPort(listen)
		listen = net.JoinHostPort(host, fmt.Sprint(sp))
	}
	l, err := net.Listen("tcp", listen)
	if err != nil {
		return false, Problem(fmt.Sprintf("The worm can't surface. Another program may be using the same port. Details: %v", err))
	}
	defer l.Close()
	w, err := newWorm(store, l.Addr().(*net.TCPAddr).Port)
	if err != nil {
		return false, err
	}
	if addrs := addresses(reach); len(addrs) > 0 {
		w.here = func() []string { return addrs }
	}
	w.inbox, w.notify = inbox, notify
	if at := l.Addr().(*net.TCPAddr); at.IP.IsUnspecified() {
		w.hears = fmt.Sprintf("0.0.0.0:%d", at.Port)
	} else {
		w.hears = at.String()
	}
	w.handle = func(c net.Conn, from Member, service string) {
		if service == "" {
			fmt.Fprintf(c, "%s heard %s", store.get().Name, from.Name)
		}
	}
	again := make(chan bool, 2)
	for _, inner := range []string{web, proxy, dns} {
		if ap, err := netip.ParseAddrPort(inner); err != nil || !ap.Addr().IsLoopback() {
			return false, Problem("Burrow's inner doors may only answer this device. Use addresses that start with 127.")
		}
	}
	inPage := newPage(w, func() { again <- true }, func() { again <- false })
	w.alert = func(why string) {
		fmt.Println(why)
		w.tellOwner(why, false)
		if window && !inPage.watched() {
			openWindow("http://" + page + "/#exit")
		}
	}
	if g, err := net.Listen("tcp", web); err == nil { // without it, everything but opening services still works
		defer g.Close()
		w.web = web
		go w.gateway(g)
	} else {
		fmt.Printf("Service addresses are off: %v\n", err)
	}
	if p, err := net.Listen("tcp", proxy); err == nil {
		defer p.Close()
		w.proxy = proxy
		go w.serveProxy(p)
	} else {
		fmt.Printf("The connection point for apps is off: %v\n", err)
	}
	me := func(netip.Addr) string { return store.get().Name }
	if u, err := net.ListenPacket("udp", dns); err == nil {
		defer u.Close()
		go w.dns.serveUDP(u, me)
	}
	if t, err := net.Listen("tcp", dns); err == nil {
		defer t.Close()
		go w.dns.serveTCP(t, me)
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt)
	defer stop()
	go w.serve(l)
	go w.keepInTouch(ctx)
	go w.keepWatch(ctx)
	go showCodes(ctx, w)
	go w.dns.keepLists(ctx)
	go inPage.serve(ctx, inside)
	if window {
		if err := openWindow("http://" + page); err != nil {
			fmt.Printf("Open http://%s in a browser.\n", page)
		}
	}

	fmt.Printf("Burrow is awake on %s. Type help for the commands.\n", store.get().Name)
	for {
		select {
		case <-ctx.Done():
			return false, nil
		case more := <-again:
			return more, nil
		case line := <-lines:
			word, rest, _ := strings.Cut(strings.TrimSpace(line), " ")
			if word == "quit" {
				return false, nil
			}
			if err := command(ctx, w, word, strings.TrimSpace(rest), reach); err != nil {
				fmt.Println(err)
			}
		}
	}
}

// isBurrow tells whether Burrow is already running there, so a second start only opens the window.
func isBurrow(page string) bool {
	r, err := (&http.Client{Timeout: 3 * time.Second}).Get("http://" + page)
	if err != nil {
		return false
	}
	defer r.Body.Close()
	got, _ := io.ReadAll(io.LimitReader(r.Body, large))
	return bytes.Contains(got, []byte("<title>SnadWorm Burrow</title>"))
}

func showCodes(ctx context.Context, w *Worm) {
	shown := ""
	for ctx.Err() == nil {
		if p := w.waiting(); p == nil {
			shown = ""
		} else if p.Code != shown {
			shown = p.Code
			fmt.Printf("%s: is the code %s on both screens? Type yes or no.\n", p.Name, p.Code)
		}
		time.Sleep(200 * time.Millisecond)
	}
}

func command(ctx context.Context, w *Worm, word, rest, reach string) error {
	switch word {
	case "":
	case "thumper":
		addrs := w.here()
		code, err := w.store.becomeThumper(addrs)
		if err != nil {
			return err
		}
		if code != "" {
			fmt.Printf("Owner code: %s\nWrite it on paper. Only this code can appoint or remove Thumpers, and it is not shown again.\n", code)
		}
		fmt.Printf("The thumper beats for snadworm%s. Devices join at %s.\n", w.network().ID, strings.Join(addrs, ", "))
	case "open", "close":
		if err := w.allowJoining(word == "open"); err != nil {
			return err
		}
		fmt.Printf("Connection mode: %s\n", word)
	case "join":
		return w.join(ctx, withPort(rest))
	case "yes", "no":
		p := w.waiting()
		if p == nil {
			return Problem("Nobody is at the gate. There is no request to answer.")
		}
		return w.decide(p.Code, word == "yes")
	case "list":
		n := w.network()
		if n == nil {
			return Problem("This worm rides alone. It is not in a network yet.")
		}
		fmt.Println(n.zone())
		for _, m := range n.Members {
			state, role := "offline", ""
			if m.Online {
				state = "online"
			}
			if m.Thumper {
				role = ", Thumper"
			} else if m.Backup {
				role = ", backup"
			}
			fmt.Printf("  %-20s %s%s\n", m.Name, state, role)
		}
	case "takeover":
		if err := w.takeOver(); err != nil {
			return err
		}
		fmt.Println("The thumper beats here now.")
	case "role":
		name, what, _ := strings.Cut(rest, " ")
		what, code, _ := strings.Cut(what, " ")
		if n := w.network(); n != nil {
			for _, m := range n.Members {
				if m.Name == name {
					if err := w.setRole(m.Key, strings.TrimPrefix(what, "none"), code); err != nil {
						return err
					}
					fmt.Printf("Role of %s: %s\n", name, what)
					return nil
				}
			}
		}
		return Problem("That device vanished into the dunes. No device in your network has that name.")
	case "share":
		s := w.store.get()
		if err := w.setOffers(rest == "on", s.FilterOn, s.Upstream); err != nil {
			return err
		}
		fmt.Println("Sharing this device's internet:", rest == "on")
	case "exit":
		key := ""
		if n := w.network(); n != nil && rest != "off" {
			i := slices.IndexFunc(n.Members, func(m Member) bool { return m.Name == rest })
			if i < 0 {
				return Problem("That device vanished into the dunes. No device in your network has that name.")
			}
			key = n.Members[i].Key
		}
		if err := w.setExit(key); err != nil {
			return err
		}
		fmt.Printf("Exit: %s. Apps on this device can use it at %s.\n", rest, w.proxy)
	case "services":
		if _, _, err := w.authority(); err != nil {
			return err
		}
		for _, v := range w.network().Services {
			if v.allows(w.key) {
				fmt.Println(w.url(v.Name))
			}
		}
		fmt.Printf("Programs on this device need to trust %s and find the addresses at %s.\n", w.caFile(), w.web)
	case "hello", "remove":
		if n := w.network(); n != nil {
			name, code, _ := strings.Cut(rest, " ")
			for _, m := range n.Members {
				if m.Name != name {
					continue
				}
				if word == "remove" {
					return w.remove(m.Key, code)
				}
				text, err := w.hello(ctx, m.Key)
				if err == nil {
					fmt.Println(text)
				}
				return err
			}
		}
		return Problem("That device vanished into the dunes. No device in your network has that name.")
	default:
		fmt.Println(help)
	}
	return nil
}

func addresses(reach string) []string {
	return strings.FieldsFunc(reach, func(r rune) bool { return r == ',' || r == ' ' })
}
