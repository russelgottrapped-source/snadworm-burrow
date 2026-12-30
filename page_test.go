package main

import (
	"encoding/json"
	"net"
	"net/http"
	"strings"
	"testing"
)

type window struct {
	t           *testing.T
	addr, token string
}

// call does what the app window does. change edits the request first, for the attacks.
func (o *window) call(path, body string, change func(*http.Request)) (int, map[string]any) {
	o.t.Helper()
	r, _ := http.NewRequest("POST", "http://"+o.addr+path, strings.NewReader(body))
	r.Header.Set("Origin", "http://"+o.addr)
	r.Header.Set("X-Burrow", o.token)
	if change != nil {
		change(r)
	}
	got, err := http.DefaultClient.Do(r)
	if err != nil {
		o.t.Fatal(err)
	}
	defer got.Body.Close()
	out := map[string]any{}
	json.NewDecoder(got.Body).Decode(&out)
	return got.StatusCode, out
}

func (o *window) must(path, body string) map[string]any {
	o.t.Helper()
	code, out := o.call(path, body, nil)
	if code != 200 {
		o.t.Fatal(path, code, out)
	}
	return out
}

func openPage(t *testing.T, w *Worm) (*Page, *window) {
	t.Helper()
	l, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	p := newPage(w, func() {}, func() {})
	p.check = func(password string) (bool, error) { return password == "right", nil } // tests never touch the real account
	go p.serve(t.Context(), l)
	return p, &window{t, l.Addr().String(), ""}
}

func (o *window) signIn() {
	o.t.Helper()
	o.token = o.must("/login", `{"password":"right"}`)["token"].(string)
}

func TestSignIn(t *testing.T) {
	w, _ := startWorm(t, "alpha")
	_, o := openPage(t, w)
	for _, path := range []string{"/state", "/thumper", "/recovery", "/restore", "/quit", "/leave", "/nothing"} {
		if code, _ := o.call(path, `{}`, nil); code != 401 {
			t.Errorf("%s without signing in gave %d", path, code)
		}
	}
	o.signIn()
	out := o.must("/state", `{}`)
	if _, leaked := out["seed"]; leaked || out["name"] != "alpha" {
		t.Error("state after signing in:", out)
	}
	for what, change := range map[string]func(*http.Request){
		"another website":    func(r *http.Request) { r.Header.Set("Origin", "https://evil.example") },
		"no website":         func(r *http.Request) { r.Header.Del("Origin") },
		"a name for this PC": func(r *http.Request) { r.Host = "evil.example" },
		"a plain link":       func(r *http.Request) { r.Method = "GET" },
	} {
		if code, _ := o.call("/state", `{}`, change); code != 403 {
			t.Errorf("%s got %d", what, code)
		}
	}
	o.must("/logout", `{}`)
	if code, _ := o.call("/state", `{}`, nil); code != 401 {
		t.Error("signing out did nothing")
	}
	for range maxWrong {
		if code, _ := o.call("/login", `{"password":"wrong"}`, nil); code != 400 {
			t.Error("a wrong password gave", code)
		}
	}
	if code, _ := o.call("/login", `{"password":"right"}`, nil); code != 400 {
		t.Error("no pause after too many wrong passwords")
	}
}

func TestPageRunsANetwork(t *testing.T) {
	host, addr := startWorm(t, "thumper")
	a, _ := startWorm(t, "alpha")
	_, h := openPage(t, host)
	_, o := openPage(t, a)
	h.signIn()
	o.signIn()
	if code, _ := h.call("/thumper", `{"address":"not an address"}`, nil); code != 400 {
		t.Error("a nonsense address was accepted")
	}
	o.must("/rename", `{"name":"My Phone"}`)
	h.must("/thumper", `{"address":"`+addr+`"}`)
	h.must("/open", `{"yes":true}`)
	o.must("/join", `{"address":"`+addr+`"}`)
	eventually(t, "a code", func() bool { return host.waiting() != nil })
	yes := `{"code":"` + a.waiting().Code + `","yes":true}`
	o.must("/decide", yes)
	h.must("/decide", yes)
	eventually(t, "online", func() bool { return online(a, a.key) })
	if m, _ := host.network().find(a.key); m.Name != "my-phone" {
		t.Error("joined as", m.Name)
	}
	if code, _ := o.call("/rename", `{"name":"other"}`, nil); code != 400 {
		t.Error("renamed inside a network")
	}
	h.must("/hello", `{"key":"`+a.key+`"}`)
	o.must("/leave", `{}`)
	eventually(t, "the Thumper forgets it", func() bool { return len(host.store.get().Network.Members) == 1 })
	if a.network() != nil {
		t.Error("still in the network after leaving")
	}
}

func TestThumperLeaves(t *testing.T) {
	host, addr := thumper(t)
	a, _ := startWorm(t, "alpha")
	bring(t, host, addr, a)
	if err := host.leave(); err != nil {
		t.Fatal(err)
	}
	eventually(t, "alpha is told", func() bool { return a.store.get().Network == nil })
	if s := host.store.get(); s.Thumper || s.Network != nil {
		t.Error("still a Thumper")
	}
}

func TestRecovery(t *testing.T) {
	host, addr := thumper(t)
	a, _ := startWorm(t, "alpha")
	bring(t, host, addr, a)
	code := ownerOf(host)
	file, err := host.makeRecovery(code)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := host.makeRecovery("AAAA-BBBB"); err == nil {
		t.Error("made a recovery file with a wrong code")
	}
	fresh, _ := startWorm(t, "new-pc")
	changed := "A" + file[1:]
	if file[0] == 'A' {
		changed = "B" + file[1:]
	}
	if fresh.restore(file, "AAAA-BBBB") == nil || fresh.restore(changed, code) == nil || fresh.restore("", code) == nil {
		t.Error("restored with a wrong code or a changed file")
	}
	if a.restore(file, code) == nil {
		t.Error("restored over an existing network")
	}
	if err := fresh.restore(file, " "+strings.ToLower(strings.ReplaceAll(code, "-", " "))); err != nil {
		t.Fatal(err)
	}
	got, want := fresh.store.get(), host.store.get()
	if got.key() != want.key() || got.Network.ID != want.Network.ID || len(got.Network.Members) != 2 {
		t.Error("the restored Thumper is not the same one")
	}
	if _, err := a.makeRecovery(code); err == nil {
		t.Error("an ordinary device made a recovery file")
	}
}

func TestHealth(t *testing.T) {
	bad := func(s Settings, home string) (out string) {
		for _, c := range health(s, s.Network, home) {
			if !c.OK {
				out += c.Text + "\n"
			}
		}
		return
	}
	host, _ := thumper(t)
	host.store.change(func(s *Settings) error { s.Reach = []string{"192.168.1.20:47800"}; return nil })
	if got := bad(host.store.get(), "192.168.1.99:47800"); !strings.Contains(got, "somewhere else") || !strings.Contains(got, "No recovery file") {
		t.Error(got)
	}
	host.makeRecovery(ownerOf(host))
	s := host.store.get()
	if got := bad(s, "192.168.1.20:47800"); strings.Contains(got, "recovery") || strings.Contains(got, "somewhere") || !strings.Contains(got, "Home network only") {
		t.Error(got)
	}
	s.Network.Members = append(s.Network.Members, Member{Name: "x", Key: "x"})
	if got := bad(s, "192.168.1.20:47800"); !strings.Contains(got, "Devices or services changed") {
		t.Error(got)
	}
}

// The page must not load anything from the internet, or put text from other devices in as HTML.
func TestPageIsSelfContained(t *testing.T) {
	for _, word := range []string{"https://", "innerHTML", "eval(", "src="} {
		if strings.Contains(string(pageHTML), word) {
			t.Errorf("the page contains %q", word)
		}
	}
	if !strings.Contains(string(pageHTML), "<title>SnadWorm Burrow</title>") {
		t.Error("a second start looks for this title")
	}
}
