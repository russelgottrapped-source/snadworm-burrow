package main

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha1"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/hex"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"log"
	"math/big"
	"net"
	"net/http"
	"net/http/httputil"
	"net/netip"
	"os"
	"path/filepath"
	"runtime"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"
)

// Services are apps on one device that the others open at https://(name).snadworm(digits).scales.
// A browser only ever talks to the Burrow on its own device. That one shows the certificate and passes the request
// through the encrypted link to the device with the app, which checks the permission itself.

const errDown = Problem("The spice field is empty. The device is online, but the app is not running on it.")

func isService(n *Network, name string) bool { _, ok := n.service(name); return ok }

// portAllowed keeps Burrow's own doors from being shared by accident.
func portAllowed(port int) bool {
	return port > 0 && port < 65536 && port != wormPort && port != pagePort && port != proxyPort
}

func (w *Worm) url(name string) string {
	_, port, _ := net.SplitHostPort(w.web)
	if port != "" && port != "443" && runtime.GOOS != "android" { // a phone's browsers come through the proxy, which needs no port
		port = ":" + port
	} else {
		port = ""
	}
	return "https://" + name + "." + w.store.get().Network.zone() + port
}

// ---------- the Thumper's list ----------

// setService adds a service, or changes the one with that name if replace is set.
func (w *Worm) setService(v Service, replace bool) error {
	v.Name = strings.ToLower(strings.TrimSpace(v.Name))
	if v.Everyone {
		v.Allow = nil
	}
	return w.changeServices(func(n *Network) error {
		if !nameRule.MatchString(v.Name) {
			return Problem("That name won't survive the desert. Use letters, numbers and hyphens, such as my-app.")
		}
		if !portAllowed(v.Port) {
			return Problem("No tunnel leads there. Use the port number the app runs on. Burrow's own ports can't be shared.")
		}
		for _, key := range append([]string{v.Device}, v.Allow...) {
			if _, ok := n.find(key); !ok {
				return Problem("That device vanished into the dunes. It is not in your network any more.")
			}
		}
		i := slices.IndexFunc(n.Services, func(o Service) bool { return o.Name == v.Name })
		switch {
		case i < 0:
			n.Services = append(n.Services, v)
		case replace:
			n.Services[i] = v
		default:
			return Problem("Another tribe already holds the name " + v.Name + ". Choose a different one, or change that service.")
		}
		return nil
	})
}

func (w *Worm) dropService(name string) error {
	return w.changeServices(func(n *Network) error {
		n.Services = slices.DeleteFunc(n.Services, func(o Service) bool { return o.Name == name })
		return nil
	})
}

func (w *Worm) changeServices(edit func(*Network) error) error {
	err := w.store.edit(func(s *Settings) error {
		if !s.Thumper {
			return Problem("Only a Thumper calls the worms. Change services on the Thumper.")
		}
		return edit(s.Network)
	})
	if err == nil {
		w.cutStrangers()
		w.broadcast()
	}
	return err
}

// ---------- the device with the app ----------

func toApp(ctx context.Context, port int) (net.Conn, error) {
	c, err := (&net.Dialer{Timeout: 5 * time.Second}).DialContext(ctx, "tcp", net.JoinHostPort("127.0.0.1", strconv.Itoa(port)))
	if err != nil {
		return nil, errDown
	}
	return c, nil
}

// host connects a member to an app on this device, if this service is ours and that member may use it.
func (w *Worm) host(c net.Conn, key, name string) {
	v, _ := w.store.get().Network.service(name)
	u := use{key: key, service: name}
	if !w.track(c, u) { // checks the permission, and keeps checking it while the connection is open
		return
	}
	defer w.untrack(c)
	app, err := toApp(context.Background(), v.Port)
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

// ---------- the device with the browser ----------

func (w *Worm) toService(ctx context.Context, name string) (net.Conn, error) {
	v, ok := w.store.get().Network.service(name)
	if !ok {
		return nil, Problem("Nothing but sand here. No service has this name.")
	}
	if !v.allows(w.key) {
		return nil, Problem("The sietch is sealed to you. This device may not open this service.")
	}
	if v.Device == w.key {
		return toApp(ctx, v.Port)
	}
	return w.dial(ctx, v.Device, name)
}

// gateway answers this device's browsers.
func (w *Worm) gateway(l net.Listener) {
	proxy := &httputil.ReverseProxy{
		Rewrite: func(r *httputil.ProxyRequest) {
			name := w.asked(r.In.Host)
			v, _ := w.store.get().Network.service(name)
			// The device is part of the address, so a kept connection is never used for a service that has moved.
			owner := sha256.Sum256([]byte(v.Device))
			r.Out.URL.Scheme, r.Out.URL.Host = "http", name+"."+hex.EncodeToString(owner[:8])
			r.Out.Host = r.In.Host
			r.SetXForwarded()
		},
		Transport: &http.Transport{
			DialContext: func(ctx context.Context, _, addr string) (net.Conn, error) {
				name, _, _ := strings.Cut(addr, ".")
				return w.toService(ctx, name)
			},
			MaxIdleConnsPerHost: 8, IdleConnTimeout: 60 * time.Second, DisableCompression: true,
		},
		ErrorHandler: func(out http.ResponseWriter, r *http.Request, err error) {
			text := Problem("The sand swallowed the call. The app stopped answering, so try again.")
			errors.As(err, &text)
			http.Error(out, string(text), http.StatusBadGateway)
		},
		ErrorLog: log.New(io.Discard, "", 0),
	}
	certs := &certMaker{w: w, made: map[string]*tls.Certificate{}}
	s := &http.Server{
		Handler: http.HandlerFunc(func(out http.ResponseWriter, r *http.Request) {
			if !isService(w.store.get().Network, w.asked(r.Host)) {
				http.Error(out, "Nothing but sand here. No service has this name.", http.StatusNotFound)
				return
			}
			proxy.ServeHTTP(out, r)
		}),
		TLSConfig:         &tls.Config{MinVersion: tls.VersionTLS12, GetCertificate: certs.get},
		ReadHeaderTimeout: 10 * time.Second, IdleTimeout: 2 * time.Minute, ErrorLog: log.New(io.Discard, "", 0),
	}
	s.ServeTLS(l, "", "")
}

// asked is the service in a web address, or "" if the address is not in our network.
func (w *Worm) asked(host string) string {
	if h, _, err := net.SplitHostPort(host); err == nil {
		host = h
	}
	n := w.store.get().Network
	if n == nil {
		return ""
	}
	name, ok := strings.CutSuffix(strings.ToLower(strings.TrimSuffix(host, ".")), "."+n.zone())
	if !ok {
		return ""
	}
	return name
}

// ---------- certificates ----------

type certMaker struct {
	w    *Worm
	mu   sync.Mutex
	made map[string]*tls.Certificate
}

func (m *certMaker) get(hello *tls.ClientHelloInfo) (*tls.Certificate, error) {
	name := m.w.asked(hello.ServerName)
	if !isService(m.w.store.get().Network, name) {
		return nil, errors.New("no such service")
	}
	host := strings.ToLower(hello.ServerName)
	m.mu.Lock()
	defer m.mu.Unlock()
	if c := m.made[host]; c != nil && time.Now().Before(c.Leaf.NotAfter.Add(-24*time.Hour)) {
		return c, nil
	}
	ca, caKey, err := m.w.authority()
	if err != nil {
		return nil, err
	}
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, err
	}
	about := &x509.Certificate{SerialNumber: serial(), Subject: pkix.Name{CommonName: host}, DNSNames: []string{host},
		NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().AddDate(0, 0, 90),
		KeyUsage: x509.KeyUsageDigitalSignature, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth}}
	der, err := x509.CreateCertificate(rand.Reader, about, ca, key.Public(), caKey)
	if err != nil {
		return nil, err
	}
	leaf, err := x509.ParseCertificate(der)
	if err != nil {
		return nil, err
	}
	c := &tls.Certificate{Certificate: [][]byte{der, ca.Raw}, PrivateKey: key, Leaf: leaf}
	m.made[host] = c
	return c, nil
}

func serial() *big.Int {
	n, _ := rand.Int(rand.Reader, new(big.Int).Lsh(big.NewInt(1), 120))
	return n
}

// caFile is the public half of our certificate authority.
func (w *Worm) caFile() string { return filepath.Join(filepath.Dir(w.store.path), "burrow-ca.crt") }

// authority signs this device's web certificates. It is limited to our own network's names, so even if somebody
// stole it, it could never vouch for a bank or any other website.
func (w *Worm) authority() (cert *x509.Certificate, key *ecdsa.PrivateKey, err error) {
	err = w.store.change(func(s *Settings) error {
		if s.Network == nil {
			return Problem("This worm rides alone. It is not in a network yet.")
		}
		if cert, err = x509.ParseCertificate(s.CACert); err == nil && slices.Equal(cert.PermittedDNSDomains, []string{s.Network.zone()}) {
			if k, err := x509.ParsePKCS8PrivateKey(s.CAKey); err == nil {
				key = k.(*ecdsa.PrivateKey)
				return nil
			}
		}
		if key, err = ecdsa.GenerateKey(elliptic.P256(), rand.Reader); err != nil {
			return err
		}
		about := &x509.Certificate{SerialNumber: serial(), Subject: pkix.Name{CommonName: "SnadWorm Burrow on " + s.Name},
			NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().AddDate(10, 0, 0),
			IsCA: true, BasicConstraintsValid: true, MaxPathLenZero: true, KeyUsage: x509.KeyUsageCertSign,
			PermittedDNSDomainsCritical: true, PermittedDNSDomains: []string{s.Network.zone()}}
		if s.CACert, err = x509.CreateCertificate(rand.Reader, about, about, key.Public(), key); err != nil {
			return err
		}
		if s.CAKey, err = x509.MarshalPKCS8PrivateKey(key); err != nil {
			return err
		}
		if cert, err = x509.ParseCertificate(s.CACert); err != nil {
			return err
		}
		// the public half, for programs that have to be told which certificates to trust
		return writeSafely(w.caFile(),
			pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: s.CACert}))
	})
	return cert, key, err
}

// visit opens a service in a browser window of its own. That window knows our names and our certificate,
// so nothing in Windows has to change for it.
func (w *Worm) visit(name string) error {
	if !isService(w.store.get().Network, name) {
		return Problem("Nothing but sand here. No service has this name.")
	}
	if w.web == "" {
		return Problem("The tunnel is blocked. Service addresses are off on this device, see Health.")
	}
	ca, _, err := w.authority()
	if err != nil {
		return err
	}
	at, err := netip.ParseAddrPort(w.web)
	if err != nil {
		return err
	}
	profile := filepath.Join(filepath.Dir(w.store.path), "browser")
	if err := os.MkdirAll(profile, 0o700); err != nil {
		return err
	}
	return appWindow("--user-data-dir="+profile, "--no-first-run", "--no-default-browser-check",
		fmt.Sprintf("--host-resolver-rules=MAP *.%s %s", w.store.get().Network.zone(), at.Addr()),
		trustFlag(ca), "--app="+w.url(name))
}

// thumb is how Windows names a certificate.
func thumb(cert []byte) string {
	if cert == nil {
		return ""
	}
	sum := sha1.Sum(cert)
	return hex.EncodeToString(sum[:])
}

// setBrowsers makes our addresses work in this PC's normal browsers, or undoes that. Only addresses of our own network
// go to Burrow, and the certificate can't vouch for any other website.
func (w *Worm) setBrowsers(on bool) error {
	old := w.store.get().Trusted
	forget := func() error {
		if old == "" {
			return nil
		}
		if err := distrust(old); err != nil {
			return err
		}
		return w.store.change(func(s *Settings) error { s.Trusted = ""; return nil })
	}
	if !on {
		if err := setPAC(""); err != nil {
			return err
		}
		return forget()
	}
	if w.web == "" || w.proxy == "" {
		return Problem("The tunnel is blocked. Another program uses one of Burrow's addresses, see Health.")
	}
	ca, _, err := w.authority()
	if err != nil {
		return err
	}
	if err := setPAC("http://" + w.proxy + "/burrow.pac"); err != nil {
		return err
	}
	if now := thumb(ca.Raw); now != old {
		if err := forget(); err != nil { // from an earlier network
			return err
		}
		if err := trust(w.caFile()); err != nil {
			setPAC("")
			return err
		}
		return w.store.change(func(s *Settings) error { s.Trusted = now; return nil })
	}
	return nil
}

// trustFlag lets one browser window accept our own certificates, and no others.
func trustFlag(ca *x509.Certificate) string {
	pin := sha256.Sum256(ca.RawSubjectPublicKeyInfo)
	return "--ignore-certificate-errors-spki-list=" + base64.StdEncoding.EncodeToString(pin[:])
}
