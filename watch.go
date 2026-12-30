package main

import (
	"context"
	"slices"
	"time"
)

// Burrow looks around twice a minute and tells the owner when a Thumper or a service stops, and when it is back.

const (
	lookEvery = 30 * time.Second
	sureAfter = 3 // looks in a row, so a restart or a short hiccup is not an alert
)

// Alert is something that stopped, came back or arrived. They are kept in memory only.
type Alert struct {
	At   int64  `json:"at"`
	Text string `json:"text"`
	OK   bool   `json:"ok"`
}

type trouble struct {
	looks      int
	text, back string
}

func (w *Worm) keepWatch(ctx context.Context) {
	for ctx.Err() == nil {
		w.look()
		select {
		case <-ctx.Done():
		case <-time.After(lookEvery):
		}
	}
}

func (w *Worm) look() {
	w.endGuests()
	w.checkApps()
	now := w.problems()
	var news []Alert
	w.mu.Lock()
	for id, p := range now {
		p.looks = w.troubles[id].looks + 1
		if p.looks == sureAfter {
			news = append(news, Alert{Text: p.text})
		}
		w.troubles[id] = p
	}
	for id, p := range w.troubles {
		if _, still := now[id]; !still {
			if p.looks >= sureAfter {
				news = append(news, Alert{Text: p.back, OK: true})
			}
			delete(w.troubles, id)
		}
	}
	w.mu.Unlock()
	for _, a := range news {
		w.tellOwner(a.Text, a.OK)
	}
}

// problems is what does not work right now. A Thumper watches everybody's services, other devices only their own.
func (w *Worm) problems() map[string]trouble {
	out := map[string]trouble{}
	s, n := w.store.get(), w.network()
	if n == nil {
		return out
	}
	for _, m := range n.Members {
		if m.Thumper && m.Key != w.key && !m.Online {
			out["thumper "+m.Key] = trouble{text: "The Thumper " + m.Name + " can't be reached.", back: "The Thumper " + m.Name + " is back."}
		}
	}
	w.mu.Lock()
	defer w.mu.Unlock()
	for _, v := range n.Services {
		mine := v.Device == w.key
		if !mine && !s.Thumper {
			continue
		}
		owner, _ := n.find(v.Device)
		t := trouble{back: "The service " + v.Name + " works again."}
		if !mine && !owner.Online {
			t.text = "The service " + v.Name + " is gone, because " + owner.Name + " is offline."
		} else if slices.Contains(w.down[v.Device], v.Name) {
			t.text = "The service " + v.Name + " on " + owner.Name + " stopped answering."
		} else {
			continue
		}
		out["service "+v.Name] = t
	}
	return out
}

func (w *Worm) tellOwner(text string, ok bool) {
	w.mu.Lock()
	w.alerts = append([]Alert{{time.Now().UnixMilli(), text, ok}}, w.alerts[:min(len(w.alerts), 19)]...)
	w.mu.Unlock()
	if w.notify != nil && !w.store.get().NoPopups {
		w.notify(text)
	}
}

// checkApps knocks on this device's own services, and tells the Thumpers when one stopped or came back.
func (w *Worm) checkApps() {
	s := w.store.get()
	if s.Network == nil {
		return
	}
	down := w.closedDoors()
	for _, v := range s.Network.Services {
		if v.Device != w.key || s.isDoor(v.Port) {
			continue
		}
		c, err := toApp(context.Background(), v.Port)
		if err != nil {
			down = append(down, v.Name)
			continue
		}
		c.Close()
	}
	w.mu.Lock()
	same := slices.Equal(w.down[w.key], down)
	w.down[w.key] = down
	w.mu.Unlock()
	if !same {
		w.tellThumpers()
	}
}

// tellThumpers repeats what this device offers after something about it changed.
func (w *Worm) tellThumpers() {
	w.mu.Lock()
	var lines []func()
	for _, c := range w.lines {
		lines = append(lines, func() { tell(c, w.offer("offer")) })
	}
	w.mu.Unlock()
	for _, say := range lines {
		say()
	}
}

// ---------- guests ----------

// expired tells whether a guest's time is up. Every device checks this itself, also while no Thumper can be reached.
func (m Member) expired() bool { return m.Until > 0 && time.Now().UnixMilli() > m.Until }

func (w *Worm) endGuests() {
	s := w.store.get()
	if s.Network == nil {
		return
	}
	for _, m := range s.Network.Members {
		if m.expired() {
			w.cutStrangers()
			if s.Thumper && m.Key != w.key && w.remove(m.Key, "") == nil {
				w.tellOwner("The visit of "+m.Name+" is over. It is out of your network.", true)
			}
		}
	}
}

// guestFor makes the device that is asking to join a guest for that many days, or with 0 a normal device.
func (w *Worm) guestFor(code string, days int) error {
	if days < 0 || days > 365 {
		return Problem("No guest stays that long. Choose between 1 and 365 days.")
	}
	w.mu.Lock()
	defer w.mu.Unlock()
	if p := w.pending; p != nil && p.Code == code && p.host {
		p.days = days
	}
	return nil
}
