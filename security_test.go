package main

import (
	"crypto/ed25519"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"math/big"
	"strings"
	"testing"
	"time"
)

// These check that a real, running Thumper refuses an outsider over the wire: a device with a valid-looking key of its
// own, but one the owner never let in. It is the same path the Moto and PC use, over Wi-Fi or USB alike.

// outsider is an uninvited device: its own fresh key, trying to talk to the Thumper's real listener.
func outsider(t *testing.T, addr string, withCert bool) (*tls.Conn, error) {
	t.Helper()
	cfg := &tls.Config{InsecureSkipVerify: true, MinVersion: tls.VersionTLS13, NextProtos: []string{"burrow/1"}}
	if withCert {
		_, priv, _ := ed25519.GenerateKey(rand.Reader)
		about := &x509.Certificate{SerialNumber: big.NewInt(1), NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().AddDate(1, 0, 0)}
		der, _ := x509.CreateCertificate(rand.Reader, about, about, priv.Public(), priv)
		cfg.Certificates = []tls.Certificate{{Certificate: [][]byte{der}, PrivateKey: priv}}
	}
	c, err := tls.Dial("tcp", addr, cfg)
	if err != nil {
		return nil, err
	}
	c.SetDeadline(time.Now().Add(5 * time.Second))
	return c, nil
}

func TestOutsiderRefused(t *testing.T) {
	host, addr := thumper(t) // a real Thumper, connection mode on

	// A device that proves no key at all. TLS 1.3 lets its Dial return before the Thumper checks, so what counts is
	// that the Thumper still refuses to act on anything it sends.
	t.Run("no client certificate", func(t *testing.T) {
		c, err := outsider(t, addr, false)
		if err != nil {
			return // refused already, which is fine
		}
		defer c.Close()
		send(c, msg{Type: "stay"})
		if m, err := receive(c, small); err == nil && m.Type == "ok" {
			t.Fatal("the Thumper acted for a device that proved no key")
		}
	})

	// A service everyone may open, so the only thing standing between the outsider and it is membership.
	host.setService(Service{Name: "films", Device: host.key, Everyone: true, Port: 9}, false)

	for _, want := range []msg{{Type: "stay"}, {Type: "direct", Name: "films"}, {Type: "exit", Name: "9.9.9.9:443"}, {Type: "dns"}, {Type: "file", Name: "x", Size: 1}} {
		c, err := outsider(t, addr, true)
		if err != nil {
			t.Fatal(err)
		}
		send(c, want)
		m, err := receive(c, small)
		if err == nil && m.Type == "ok" {
			t.Fatalf("an outsider got %q accepted with ok", want.Type)
		}
		c.Close()
	}
}

func TestOutsiderCannotJoinClosed(t *testing.T) {
	host, addr := thumper(t)
	host.allowJoining(false)
	c, err := outsider(t, addr, true)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	send(c, msg{Type: "join", Name: "sneak", Commit: make([]byte, 32)})
	m, _ := receive(c, small)
	if m.Type != "no" || m.Name != "closed" {
		t.Fatalf("a Thumper with connection mode off answered a join with %+v", m)
	}
}

func TestOutsiderOversizedMessage(t *testing.T) {
	_, addr := thumper(t)
	c, err := outsider(t, addr, true)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	send(c, msg{Type: "join", Name: strings.Repeat("A", 6000)}) // past the 4096 a stranger may send
	c.SetReadDeadline(time.Now().Add(3 * time.Second))
	if _, err := receive(c, small); err == nil {
		t.Fatal("the Thumper read a stranger's oversized message instead of cutting it off")
	}
}
