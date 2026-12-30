package main

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/hkdf"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"slices"
	"strings"
)

// The owner code has 130 random bits, so it can't be guessed and needs no slow password hashing.
func recoveryLock(code string) (cipher.AEAD, error) {
	key, err := hkdf.Key(sha256.New, []byte(readCode(code)), nil, "burrow recovery 1", 32)
	if err != nil {
		return nil, err
	}
	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	return cipher.NewGCMWithRandomNonce(block)
}

// deviceList changes whenever a device or service does, so an outdated recovery file is noticed.
func deviceList(s Settings) string {
	var keys []byte
	if s.Network != nil {
		for _, m := range s.Network.Members {
			keys = append(keys, m.Key...)
		}
		list := slices.Clone(s.Network.Services)
		for i := range list {
			list[i].Mark, list[i].Since = Mark{}, 0
		}
		services, _ := json.Marshal(list)
		keys = append(keys, services...)
	}
	return base64.StdEncoding.EncodeToString(digest([]byte(s.Name), keys))
}

// makeRecovery locks this Thumper's identity and device list in a file that opens with the owner code.
func (w *Worm) makeRecovery(code string) (file string, err error) {
	lock, err := recoveryLock(code)
	if err != nil {
		return "", err
	}
	err = w.store.change(func(s *Settings) error {
		if !s.Thumper {
			return Problem("No thumper planted here. Only a Thumper needs a recovery file.")
		}
		if _, err := s.Network.owns(code); err != nil {
			return err
		}
		s.Backup = deviceList(*s)
		copied := *s
		copied.CAKey, copied.CACert, copied.Trusted = nil, nil, "" // the new PC makes its own web certificates
		data, err := json.Marshal(copied)
		file = base64.StdEncoding.EncodeToString(lock.Seal(nil, nil, data, nil))
		return err
	})
	return file, err
}

// restore turns this device into the Thumper from a recovery file. Burrow has to start again after it.
func (w *Worm) restore(file, code string) error {
	lock, err := recoveryLock(code)
	if err != nil {
		return err
	}
	sealed, err := base64.StdEncoding.DecodeString(strings.TrimSpace(file))
	var old Settings
	if err == nil {
		var data []byte
		if data, err = lock.Open(nil, nil, sealed, nil); err == nil {
			err = json.Unmarshal(data, &old)
		}
	}
	if err != nil || len(old.Seed) != 32 || !old.Thumper || !nameRule.MatchString(old.Name) || !fits(old.Network, old.key(), old.key()) {
		return Problem("The water of life rejects you. The code does not open this recovery file.")
	}
	return w.store.change(func(s *Settings) error {
		if s.Network != nil {
			return Problem("This worm already has a network. Leave that one first.")
		}
		*s = old
		return nil
	})
}
