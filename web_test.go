package main

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

// browser opens addresses through w's gateway and trusts only w's own certificate, as a real browser would.
func browser(t *testing.T, w *Worm) *http.Client {
	t.Helper()
	l, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { l.Close() })
	go w.gateway(l)
	ca, _, err := w.authority()
	if err != nil {
		t.Fatal(err)
	}
	trusted := x509.NewCertPool()
	trusted.AddCert(ca)
	return &http.Client{Timeout: 10 * time.Second, Transport: &http.Transport{TLSClientConfig: &tls.Config{RootCAs: trusted},
		DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
			return (&net.Dialer{}).DialContext(ctx, "tcp", l.Addr().String())
		}}}
}

func read(b *http.Client, url string) (int, string) {
	r, err := b.Get(url)
	if err != nil {
		return 0, err.Error()
	}
	defer r.Body.Close()
	text, _ := io.ReadAll(r.Body)
	return r.StatusCode, string(text)
}

func TestServices(t *testing.T) {
	app := httptest.NewServer(http.HandlerFunc(func(out http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/slow" { // like an AI answering word by word
			out.Header().Set("Content-Type", "text/event-stream")
			for {
				if _, err := fmt.Fprint(out, "word "); err != nil {
					return
				}
				out.(http.Flusher).Flush()
				select {
				case <-r.Context().Done():
					return
				case <-time.After(20 * time.Millisecond):
				}
			}
		}
		fmt.Fprint(out, r.Host, " ", r.Header.Get("X-Forwarded-Proto"), " ", r.URL.Path)
	}))
	defer app.Close()
	port := app.Listener.Addr().(*net.TCPAddr).Port

	host, addr := thumper(t)
	a, _ := startWorm(t, "alpha")
	b, _ := startWorm(t, "beta")
	bring(t, host, addr, a)
	bring(t, host, addr, b)
	if a.setService(Service{Name: "x", Device: a.key, Port: port, Everyone: true}, false) == nil {
		t.Error("an ordinary device added a service")
	}
	for what, v := range map[string]Service{"a bad name": {Name: "a.b", Device: b.key, Port: port}, "Burrow's own page": {Name: "x", Device: b.key, Port: pagePort},
		"an unknown device": {Name: "x", Device: "x", Port: port}, "an unknown visitor": {Name: "x", Device: b.key, Port: port, Allow: []string{"x"}}} {
		if host.setService(v, false) == nil {
			t.Error(what, "was accepted")
		}
	}
	ai := Service{Name: "ai", Device: b.key, Port: port, Allow: []string{a.key}}
	if err := host.setService(ai, false); err != nil {
		t.Fatal(err)
	}
	if host.setService(ai, false) == nil {
		t.Error("the same name was added twice")
	}
	knows := func(w *Worm) func() bool { return func() bool { return isService(w.store.get().Network, "ai") } }
	eventually(t, "alpha hears of it", knows(a))
	eventually(t, "beta hears of it", knows(b))

	url := a.url("ai")
	web := browser(t, a)
	want := strings.TrimPrefix(url, "https://") + " https /v1"
	if code, text := read(web, url+"/v1"); code != 200 || text != want {
		t.Errorf("alpha got %d %q, want %q", code, text, want)
	}
	if code, text := read(browser(t, b), url+"/v1"); code != 200 || text != want {
		t.Errorf("the device with the app got %d %q", code, text)
	}
	if code, text := read(browser(t, host), url); code != 502 || !strings.Contains(text, "sealed") {
		t.Errorf("a device without permission got %d %q", code, text)
	}
	if c, err := host.dial(context.Background(), b.key, "ai"); err == nil {
		c.Close()
		t.Error("the device with the app did not check the permission itself")
	}
	if code, text := read(web, strings.Replace(url, "ai.", "nothing.", 1)); code != 0 {
		t.Errorf("an unknown service got %d %q", code, text)
	}

	// taking the permission away ends an answer that is still going
	r, err := web.Get(url + "/slow")
	if err != nil {
		t.Fatal(err)
	}
	defer r.Body.Close()
	if _, err := io.ReadFull(r.Body, make([]byte, 20)); err != nil {
		t.Fatal(err)
	}
	ai.Allow = nil
	if err := host.setService(ai, true); err != nil {
		t.Fatal(err)
	}
	ended := make(chan struct{})
	go func() { io.Copy(io.Discard, r.Body); close(ended) }()
	select {
	case <-ended:
	case <-time.After(5 * time.Second):
		t.Error("the open connection survived losing permission")
	}
	if code, _ := read(web, url); code != 502 {
		t.Error("still open after losing permission:", code)
	}

	ai.Everyone = true
	host.setService(ai, true)
	eventually(t, "open again", func() bool { code, _ := read(web, url); return code == 200 })
	app.CloseClientConnections()
	app.Close()
	if code, text := read(web, url); code != 502 || !strings.Contains(text, "not running") {
		t.Errorf("a stopped app gave %d %q", code, text)
	}
	host.remove(b.key, "")
	eventually(t, "the service leaves with its device", func() bool { return !knows(a)() && !knows(host)() })
}

func TestCertificates(t *testing.T) {
	host, _ := thumper(t)
	ca, key, err := host.authority()
	if err != nil {
		t.Fatal(err)
	}
	again, _, _ := host.authority()
	if !again.Equal(ca) {
		t.Error("the certificate changes every time")
	}
	trusted := x509.NewCertPool()
	trusted.AddCert(ca)
	for name, good := range map[string]bool{"ai." + host.network().zone(): true, "example.com": false} {
		about := &x509.Certificate{SerialNumber: serial(), DNSNames: []string{name}, NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(time.Hour)}
		der, _ := x509.CreateCertificate(nil, about, ca, key.Public(), key)
		c, err := x509.ParseCertificate(der)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := c.Verify(x509.VerifyOptions{DNSName: name, Roots: trusted}); (err == nil) != good {
			t.Errorf("certificate for %s: %v", name, err)
		}
	}
	code := ownerOf(host)
	file, err := host.makeRecovery(code)
	if err != nil {
		t.Fatal(err)
	}
	fresh, _ := startWorm(t, "new-pc")
	if err := fresh.restore(file, code); err != nil || fresh.store.get().CAKey != nil {
		t.Error("the certificate key left the device:", err)
	}
}
