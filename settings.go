package main

import (
	"crypto/ed25519"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"math/big"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"sync"
	"time"
)

// Problem is shown to the user as is.
type Problem string

func (p Problem) Error() string { return string(p) }

// Member is one Burrow in the network. Its key is who it is; the name is only for people.
type Member struct {
	Name     string   `json:"name"`
	Key      string   `json:"key"`
	Thumper  bool     `json:"thumper,omitempty"`
	Addrs    []string `json:"addrs,omitempty"`  // where it may be reached directly
	Online   bool     `json:"online,omitempty"` // only in what a Thumper sends, never saved
	Exit     bool     `json:"exit,omitempty"`   // a Soundworm: others may use its internet
	Filter   bool     `json:"filter,omitempty"` // a Soundworm: others may use its ad blocking
	Backup   bool     `json:"backup,omitempty"` // approved to take over when no Thumper can be reached
	Joined   int64    `json:"joined,omitempty"`
	TookOver int64    `json:"took_over,omitempty"` // a backup that runs as a Thumper, under the role of that time
	Until    int64    `json:"until,omitempty"`     // a guest: when its visit is over
	Now      []string `json:"now,omitempty"`       // where it is right now, only in what a Thumper sends
	Mark
}

// Network is one group of Burrows. The five digits are its name, not a password.
type Network struct {
	ID       string           `json:"id"`
	Members  []Member         `json:"members"`
	Services []Service        `json:"services,omitempty"`
	Gone     map[string]Mark  `json:"gone,omitempty"` // what was removed, when and by whom
	Owner    string           `json:"owner"`          // the public half of the owner code
	Roles    map[string]Grant `json:"roles,omitempty"`
}

// Service is an app on one device that others can open at https://(name).snadworm(digits).scales.
type Service struct {
	Name     string   `json:"name"`
	Device   string   `json:"device"` // the key of the device it runs on
	Port     int      `json:"port"`
	Everyone bool     `json:"everyone,omitempty"`
	Allow    []string `json:"allow,omitempty"` // otherwise only these keys, and the device itself
	Since    int64    `json:"since,omitempty"` // when that device joined, so a removal also ends its services
	Mark
}

func (s Service) allows(key string) bool {
	return s.Everyone || key == s.Device || slices.Contains(s.Allow, key)
}

func (n *Network) service(name string) (Service, bool) {
	if n != nil {
		for _, s := range n.Services {
			if s.Name == name {
				return s, true
			}
		}
	}
	return Service{}, false
}

func (n *Network) find(key string) (Member, bool) {
	if n != nil {
		for _, m := range n.Members {
			if m.Key == key {
				return m, true
			}
		}
	}
	return Member{}, false
}

func (n *Network) zone() string { return "snadworm" + n.ID + ".scales" }

type Ads struct {
	On    bool     `json:"on"`
	Lists []string `json:"lists"`
	Allow []string `json:"allow"`
	Block []string `json:"block"`
}

type Settings struct {
	Name    string   `json:"name"`
	Seed    []byte   `json:"seed"`    // this device's private key, never leaves it
	Thumper bool     `json:"thumper"` // this device keeps the network together
	Reach   []string `json:"reach"`   // a Thumper's addresses, for devices that look for it
	Via     string   `json:"via"`     // the address we joined through, in case the others change
	Network *Network `json:"network"`
	Backup  string   `json:"backup"`           // which devices the last recovery file holds
	CAKey   []byte   `json:"ca_key,omitempty"` // signs this device's own web certificates, never leaves it
	CACert  []byte   `json:"ca_cert,omitempty"`
	Ads     Ads      `json:"ads"`

	// this device as a Soundworm for others
	ExitOn   bool   `json:"exit_on,omitempty"`
	FilterOn bool   `json:"filter_on,omitempty"`
	Upstream string `json:"upstream,omitempty"` // optional SOCKS5 address that exit traffic leaves through

	// the Soundworms this device uses
	Exit     string `json:"exit,omitempty"`   // a key, or "" for this device's own internet
	Paused   string `json:"paused,omitempty"` // why the exit stopped. Nothing goes out until the owner decides
	Resolver string `json:"resolver,omitempty"`

	Links    []Link `json:"links,omitempty"`     // other networks this Thumper is linked with
	Trusted  string `json:"trusted,omitempty"`   // the certificate this PC's own browsers trust, if the owner turned that on
	NoPopups bool   `json:"no_popups,omitempty"` // alerts only show under Health
	NoFiles  bool   `json:"no_files,omitempty"`  // files from other devices are refused
	Port     int    `json:"port,omitempty"`      // the port other devices connect to on this Thumper, 0 = default 47800
}

type Store struct {
	mu   sync.RWMutex
	path string
	s    Settings
	kept string // the last day a copy was made
}

var (
	nameRule = regexp.MustCompile(`^[a-z0-9]([a-z0-9-]{0,40}[a-z0-9])?$`)
	idRule   = regexp.MustCompile(`^[1-9][0-9]{4}$`)
)

// cleanName turns a PC name such as KARL_VALPO into one that is allowed in web addresses.
func cleanName(text string) string {
	name := strings.Map(func(r rune) rune {
		switch {
		case r >= 'a' && r <= 'z', r >= '0' && r <= '9':
			return r
		case r == '_', r == '-', r == ' ', r == '.':
			return '-'
		}
		return -1
	}, strings.ToLower(text))
	name = strings.Trim(name, "-")
	if len(name) > 42 {
		name = strings.TrimRight(name[:42], "-")
	}
	if name == "" {
		return "device"
	}
	return name
}

func openStore(dir, pcName string) (*Store, error) {
	st := &Store{path: filepath.Join(dir, "settings.json")}
	data, err := os.ReadFile(st.path)
	if errors.Is(err, os.ErrNotExist) {
		st.s = Settings{Name: cleanName(pcName), Seed: make([]byte, ed25519.SeedSize), Ads: Ads{On: true, Lists: []string{"ads"}}}
		rand.Read(st.s.Seed)
		if err := os.MkdirAll(dir, 0o700); err != nil {
			return nil, err
		}
		return st, st.write()
	}
	if err != nil {
		return nil, err
	}
	// A damaged file is an error, not a fresh start: it holds the key and the network.
	if err := json.Unmarshal(data, &st.s); err != nil {
		return nil, fmt.Errorf("the settings in %s are damaged. Replace that file with the newest one from the backups folder next to it. Details: %w", st.path, err)
	}
	if len(st.s.Seed) != ed25519.SeedSize {
		return nil, fmt.Errorf("the settings in %s are damaged: the key is missing", st.path)
	}
	return st, nil
}

// get returns a copy, so nobody changes settings without saving them.
func (st *Store) get() Settings {
	st.mu.RLock()
	defer st.mu.RUnlock()
	return st.copy()
}

func (st *Store) copy() (out Settings) {
	data, _ := json.Marshal(st.s)
	json.Unmarshal(data, &out)
	return out
}

// change saves what edit did, or nothing at all if edit or the disk refuses.
func (st *Store) change(edit func(*Settings) error) error {
	st.mu.Lock()
	defer st.mu.Unlock()
	before := st.copy()
	err := edit(&st.s)
	if err == nil {
		err = st.write()
	}
	if err != nil {
		st.s = before
	}
	return err
}

func (st *Store) write() error {
	data, err := json.MarshalIndent(st.s, "", " ")
	if err != nil {
		return err
	}
	st.keepCopy()
	return writeSafely(st.path, data)
}

// keepCopy sets the file aside before the first change of the day, and keeps a week of those.
func (st *Store) keepCopy() {
	today := time.Now().Format(time.DateOnly)
	if st.kept == today {
		return
	}
	old, err := os.ReadFile(st.path)
	if err != nil {
		return // nothing saved yet
	}
	st.kept = today
	dir := filepath.Join(filepath.Dir(st.path), "backups")
	file := filepath.Join(dir, "settings-"+today+".json")
	if _, err := os.Stat(file); err == nil {
		return
	}
	if err = os.MkdirAll(dir, 0o700); err == nil {
		err = writeSafely(file, old)
	}
	if err != nil {
		fmt.Printf("Today's copy of the settings could not be made: %v\n", err)
		return
	}
	all, _ := filepath.Glob(filepath.Join(dir, "settings-*.json")) // sorted, so the oldest is first
	for _, f := range all[:max(0, len(all)-7)] {
		os.Remove(f)
	}
}

// writeSafely leaves the old file as it was unless the new one is complete.
func writeSafely(path string, data []byte) error {
	draft := path + ".new"
	err := os.WriteFile(draft, data, 0o600)
	for try := 0; err == nil && try < 40; try++ {
		if err = os.Rename(draft, path); err == nil || !errors.Is(err, os.ErrPermission) {
			return err
		}
		err = nil // on Windows a virus scanner can hold a new file for a moment
		time.Sleep(50 * time.Millisecond)
	}
	if err == nil {
		err = os.Rename(draft, path)
	}
	return err
}

func (s Settings) key() string {
	return keyText(ed25519.NewKeyFromSeed(s.Seed).Public().(ed25519.PublicKey))
}

func keyText(k ed25519.PublicKey) string { return base64.StdEncoding.EncodeToString(k) }

// becomeThumper makes this device keep a network of its own. reach is where other devices can find it.
// For a new network it returns the owner code, which is saved nowhere.
func (st *Store) becomeThumper(reach []string) (code string, err error) {
	digits, err := rand.Int(rand.Reader, big.NewInt(90000))
	if err != nil {
		return "", err
	}
	err = st.edit(func(s *Settings) error {
		if s.Network != nil && !s.Thumper {
			return Problem("This worm already follows a Thumper. Leave that network first.")
		}
		if s.Network == nil {
			code = newCode()
			owner, err := ownerKey(code)
			if err != nil {
				return err
			}
			s.Network = &Network{ID: fmt.Sprint(10000 + digits.Int64()), Owner: keyText(owner.Public().(ed25519.PublicKey))}
			if err := s.Network.grant(code, s.key(), "thumper"); err != nil {
				return err
			}
			s.Network.Members = []Member{{Name: s.Name, Key: s.key(), Joined: s.Network.clock()}}
		}
		s.Thumper, s.Reach = true, reach
		i := slices.IndexFunc(s.Network.Members, func(m Member) bool { return m.Key == s.key() })
		s.Network.Members[i].Addrs = reach
		return nil
	})
	return code, err
}
