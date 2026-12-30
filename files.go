package main

import (
	"context"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
	"unicode"
)

// Send to device: a file goes straight into the other device's Burrow folder, encrypted like everything else.

const maxFile = 50 << 30

var saving sync.Mutex // so two files with the same name can't replace each other

// moving is a connection that may take as long as it needs, as long as something keeps coming.
type moving struct{ net.Conn }

func (m moving) Read(p []byte) (int, error) {
	m.SetDeadline(time.Now().Add(time.Minute))
	return m.Conn.Read(p)
}
func (m moving) Write(p []byte) (int, error) {
	m.SetDeadline(time.Now().Add(time.Minute))
	return m.Conn.Write(p)
}

func (w *Worm) sendFile(ctx context.Context, key, name string, size int64, from io.Reader) error {
	if size < 0 || size > maxFile {
		return Problem("Too much spice for one carryall. A file can be 50 GB at most.")
	}
	c, err := w.request(ctx, key, msg{Type: "file", Name: cleanFile(name), Size: size}, 10*time.Second)
	if err != nil {
		return err
	}
	defer c.Close()
	if _, err = io.CopyN(moving{c}, from, size); err == nil {
		c.SetDeadline(time.Now().Add(time.Minute))
		var m msg
		if m, err = receive(c, small); err == nil && m.Type == "ok" {
			return nil
		}
	}
	return Problem("The carryall went down. The file did not arrive, so send it again.")
}

// takeFile saves a file from another device. Guests can't send any.
func (w *Worm) takeFile(c net.Conn, from Member, m msg) {
	if w.store.get().NoFiles || from.Until > 0 || w.inbox == "" || m.Size < 0 || m.Size > maxFile {
		send(c, msg{Type: "no", Name: "files"})
		c.Close()
		return
	}
	if !w.track(c, use{key: from.Key}) {
		return
	}
	defer w.untrack(c)
	name, err := w.saveFile(c, m)
	if err != nil {
		fmt.Printf("A file from %s did not arrive: %v\n", from.Name, err)
		return
	}
	c.SetDeadline(time.Now().Add(10 * time.Second))
	send(c, msg{Type: "ok"})
	w.tellOwner(from.Name+" sent you "+name+". It is in "+w.inbox+".", true)
}

func (w *Worm) saveFile(c net.Conn, m msg) (string, error) {
	if err := os.MkdirAll(w.inbox, 0o755); err != nil {
		return "", err
	}
	draft, err := os.CreateTemp(w.inbox, "arriving-*.part")
	if err != nil {
		return "", err
	}
	defer os.Remove(draft.Name()) // does nothing once the file has its own name
	if err = send(c, msg{Type: "ok"}); err == nil {
		_, err = io.CopyN(draft, moving{c}, m.Size)
	}
	if closed := draft.Close(); err != nil || closed != nil {
		return "", fmt.Errorf("%v %v", err, closed)
	}
	saving.Lock()
	defer saving.Unlock()
	name := cleanFile(m.Name)
	end := filepath.Ext(name)
	for start, k := strings.TrimSuffix(name, end), 2; ; k++ {
		if _, err := os.Lstat(filepath.Join(w.inbox, name)); os.IsNotExist(err) {
			break
		} else if err != nil {
			return "", err
		}
		name = fmt.Sprintf("%s (%d)%s", start, k, end)
	}
	return name, os.Rename(draft.Name(), filepath.Join(w.inbox, name))
}

// cleanFile keeps a name from another device inside the folder, and from looking like something it is not.
func cleanFile(name string) string {
	name = name[strings.LastIndexAny(name, `/\`)+1:]
	name = strings.Map(func(r rune) rune {
		if !unicode.IsPrint(r) || r == unicode.ReplacementChar || strings.ContainsRune(`<>:"|?*`, r) {
			return '_'
		}
		return r
	}, name)
	if len(name) > 150 { // the end has the kind of file
		name = strings.ToValidUTF8(name[len(name)-150:], "")
	}
	name = strings.Trim(name, ". ")
	if name == "" || !filepath.IsLocal(name) { // such as CON, which means something else to Windows
		name = "file-" + name
	}
	return name
}
