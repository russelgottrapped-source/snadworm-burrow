package main

import (
	"context"
	"errors"
	"fmt"
	"net"
	"regexp"
	"slices"
	"strconv"
	"time"
)

// Two networks stay separate, but their Thumpers can be linked. Each side chooses which of its services the other may
// use. The other Thumper opens a door for such a service: a port on itself that leads to it. That door is then shared
// like any other app, so each network keeps deciding by itself which of its devices may use it.
//
// shortcut: a link belongs to one Thumper on each side and stops while that one is off. Sign links and send them along
// with the network's list if a second Thumper has to take them over.
// shortcut: other programs on the Thumper can use an open door too, as they can with any app on it.

var zoneRule = regexp.MustCompile(`^snadworm[1-9][0-9]{4}$`)

// Link is the Thumper of another network.
type Link struct {
	Key   string   `json:"key"`
	Name  string   `json:"name"` // the other network, such as snadworm12345
	Addrs []string `json:"addrs"`
	Share []string `json:"share,omitempty"` // which of our services they may use
	Doors []Door   `json:"doors,omitempty"` // which of theirs we use
}

type Door struct {
	Service string `json:"service"` // its name over there
	Port    int    `json:"port"`    // where it answers here
}

func (s Settings) link(key string) (Link, bool) {
	i := slices.IndexFunc(s.Links, func(l Link) bool { return l.Key == key })
	if i < 0 {
		return Link{}, false
	}
	return s.Links[i], true
}

func (s Settings) isDoor(port int) bool {
	return slices.ContainsFunc(s.Links, func(l Link) bool {
		return slices.ContainsFunc(l.Doors, func(d Door) bool { return d.Port == port })
	})
}

// addLink saves a link after both owners compared the code. Linking again keeps what was shared.
func (w *Worm) addLink(l Link) error {
	return w.store.change(func(s *Settings) error {
		if !s.Thumper {
			return Problem("Only a Thumper calls the worms. Link networks on the Thumper.")
		}
		i := slices.IndexFunc(s.Links, func(o Link) bool { return o.Key == l.Key })
		if i < 0 {
			s.Links = append(s.Links, l)
			return nil
		}
		l.Share, l.Doors = s.Links[i].Share, s.Links[i].Doors
		s.Links[i] = l
		return nil
	})
}

func (w *Worm) changeLink(key string, edit func(*Settings, *Link) error) error {
	return w.store.change(func(s *Settings) error {
		for i := range s.Links {
			if s.Links[i].Key == key {
				return edit(s, &s.Links[i])
			}
		}
		return Problem("That tribe has moved on. The networks are not linked any more.")
	})
}

// share chooses which of our services the linked network may use.
func (w *Worm) share(key string, names []string) error {
	n := w.store.get().Network
	for _, name := range names {
		v, ok := n.service(name)
		if !ok {
			return Problem("Nothing but sand here. No service has this name.")
		}
		if !v.allows(w.key) {
			return Problem("This Thumper passes " + name + " along, so allow it to open that service first, under Services.")
		}
		if w.store.get().isDoor(v.Port) && v.Device == w.key {
			return Problem("That spice belongs to another tribe. " + name + " comes from a linked network, so you can't pass it on.")
		}
	}
	err := w.changeLink(key, func(_ *Settings, l *Link) error { l.Share = names; return nil })
	w.cutStrangers()
	return err
}

// unlink ends a link from this side, and tells the other side if it can be reached.
func (w *Worm) unlink(key string) error {
	l, ok := w.store.get().link(key)
	if !ok {
		return Problem("That tribe has moved on. The networks are not linked any more.")
	}
	w.dropLink(key)
	go func() {
		if c, err := w.askLink(l, msg{Type: "unlink"}); err == nil {
			c.Close()
		}
	}()
	return nil
}

func (w *Worm) dropLink(key string) {
	l, _ := w.store.get().link(key)
	for _, d := range l.Doors {
		w.setDoor(key, d.Service, false)
	}
	w.changeLink(key, func(s *Settings, _ *Link) error {
		s.Links = slices.DeleteFunc(s.Links, func(o Link) bool { return o.Key == key })
		return nil
	})
	w.cutStrangers()
}

// ---------- the side with the service ----------

// answerLink helps a linked Thumper: with the names of what it may use, or with a connection to one of those.
func (w *Worm) answerLink(c net.Conn, key string, m msg) {
	s := w.store.get()
	l, ok := s.link(key)
	switch {
	case !ok || !s.Thumper:
		send(c, msg{Type: "no", Name: "stranger"})
		c.Close()
	case m.Type == "unlink":
		send(c, msg{Type: "ok"})
		c.Close()
		w.dropLink(key)
		w.tellOwner("The link with "+l.Name+" was ended by the other side.", true)
	case m.Name == "":
		send(c, msg{Type: "ok", Names: l.Share})
		c.Close()
	default:
		if !w.track(c, use{key: key, service: m.Name, offer: "link"}) {
			return
		}
		defer w.untrack(c)
		app, err := w.toService(context.Background(), m.Name)
		if err != nil {
			send(c, msg{Type: "no", Name: "down"})
			return
		}
		if send(c, msg{Type: "ok"}) != nil {
			app.Close()
			return
		}
		c.SetDeadline(time.Time{})
		join(c, app)
	}
}

// ---------- the side that uses it ----------

func (w *Worm) askLink(l Link, m msg) (net.Conn, error) {
	for _, addr := range l.Addrs {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		c, err := w.reach(ctx, addr, l.Key)
		cancel()
		if err == nil {
			return begin(c, m, 20*time.Second)
		}
	}
	return nil, Problem("No thumper beats out there. The Thumper of " + l.Name + " can't be reached.")
}

// theirs lists what a linked network shares with us.
func (w *Worm) theirs(key string) ([]string, error) {
	l, ok := w.store.get().link(key)
	if !ok {
		return nil, Problem("That tribe has moved on. The networks are not linked any more.")
	}
	for _, addr := range l.Addrs {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		c, err := w.reach(ctx, addr, key)
		cancel()
		if err != nil {
			continue
		}
		defer c.Close()
		c.SetDeadline(time.Now().Add(10 * time.Second))
		send(c, msg{Type: "linked"})
		m, err := receive(c, large)
		if err != nil || m.Type != "ok" {
			return nil, Problem("The worm turned away. " + l.Name + " does not accept this link any more, so link the networks again.")
		}
		return slices.DeleteFunc(m.Names, func(n string) bool { return !nameRule.MatchString(n) }), nil
	}
	return nil, Problem("No thumper beats out there. The Thumper of " + l.Name + " can't be reached.")
}

// setDoor starts or stops using one of their services. It gets a name such as movies-12345 here.
func (w *Worm) setDoor(key, service string, open bool) error {
	l, ok := w.store.get().link(key)
	if !ok || !nameRule.MatchString(service) {
		return Problem("That tribe has moved on. The networks are not linked any more.")
	}
	name := service[:min(len(service), 36)] + "-" + l.Name[len(l.Name)-5:]
	if !open {
		err := w.changeLink(key, func(_ *Settings, l *Link) error {
			l.Doors = slices.DeleteFunc(l.Doors, func(d Door) bool { return d.Service == service })
			return nil
		})
		w.syncDoors()
		if v, ok := w.store.get().Network.service(name); ok && v.Device == w.key {
			w.dropService(name)
		}
		return err
	}
	if slices.ContainsFunc(l.Doors, func(d Door) bool { return d.Service == service }) {
		return Problem("That door is open already. The service is called " + name + ".")
	}
	free, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return err
	}
	port := free.Addr().(*net.TCPAddr).Port
	free.Close()
	// Only this Thumper may open it at first. The owner chooses the others under Services.
	if err := w.setService(Service{Name: name, Device: w.key, Port: port}, false); err != nil {
		return err
	}
	if err := w.changeLink(key, func(_ *Settings, l *Link) error {
		l.Doors = append(l.Doors, Door{service, port})
		return nil
	}); err != nil {
		w.dropService(name)
		return err
	}
	w.syncDoors()
	return nil
}

// syncDoors opens and closes doors until they are the ones in the settings.
func (w *Worm) syncDoors() {
	s := w.store.get()
	want := map[string]func(net.Conn){}
	for _, l := range s.Links {
		for _, d := range l.Doors {
			want[net.JoinHostPort("127.0.0.1", strconv.Itoa(d.Port))] = func(app net.Conn) {
				far, err := w.askLink(l, msg{Type: "linked", Name: d.Service})
				if err != nil {
					app.Close()
					return
				}
				join(app, far)
			}
		}
	}
	w.mu.Lock()
	defer w.mu.Unlock()
	for addr, l := range w.doors {
		if want[addr] == nil {
			l.Close()
			delete(w.doors, addr)
		}
	}
	for addr, pass := range want {
		if w.doors[addr] != nil {
			continue
		}
		l, err := net.Listen("tcp4", addr)
		if err != nil {
			fmt.Printf("The door at %s is blocked: %v\n", addr, err) // tried again at the next look
			continue
		}
		w.doors[addr] = l
		go func() {
			for {
				c, err := l.Accept()
				if errors.Is(err, net.ErrClosed) {
					return
				}
				if err != nil {
					time.Sleep(100 * time.Millisecond)
					continue
				}
				go pass(c)
			}
		}()
	}
}

// closedDoors names our services that lead to a linked network and don't work now.
func (w *Worm) closedDoors() (down []string) {
	s := w.store.get()
	if len(s.Links) == 0 {
		return nil
	}
	w.syncDoors()
	for _, l := range s.Links {
		if len(l.Doors) == 0 {
			continue
		}
		names, err := w.theirs(l.Key)
		for _, d := range l.Doors {
			if err == nil && slices.Contains(names, d.Service) {
				continue
			}
			for _, v := range s.Network.Services {
				if v.Device == w.key && v.Port == d.Port {
					down = append(down, v.Name)
				}
			}
		}
	}
	return
}
