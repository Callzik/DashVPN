package main

import (
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"time"
)

// Only the latest verified candidate per physical network and group survives restart.
// The file contains hashes and timestamps, never the adapter GUID or subscription.
type startHint struct {
	ID    string
	Saved int64
}
type startHints map[string]startHint

const hintFile = "start-v1.json"

func readHints(dir string) startHints {
	h := startHints{}
	if dir == "" {
		return h
	}
	path := filepath.Join(dir, hintFile)
	if st, err := os.Stat(path); err != nil || st.Size() > 16384 {
		return h
	}
	b, err := os.ReadFile(path)
	if err != nil || json.Unmarshal(b, &h) != nil || h == nil || len(h) > 32 {
		return startHints{}
	}
	return h
}

func hintBucket(network, group string) string {
	return fmt.Sprintf("%x", sha256.Sum256([]byte(network+":"+group)))
}

func (h startHint) valid(now time.Time) bool {
	age := now.Sub(time.UnixMilli(h.Saved))
	return len(h.ID) == 64 && h.Saved > 0 && age >= 0 && age < 24*time.Hour
}

func (h startHints) remembered(servers []*Server, network, group string, now time.Time) *Server {
	entry := h[hintBucket(network, group)]
	if network == "" || !entry.valid(now) {
		return nil
	}
	for _, s := range servers {
		if s.fingerprint == entry.ID && s.eligibleForStart(group) {
			return s
		}
	}
	return nil
}

// Called with Core.mu held. A failed transfer invalidates only its own hint.
func (c *Core) recordQuality(s *Server, network, group string, ok bool, ping int, now time.Time) {
	key := s.qualityKey(network, group)
	c.quality.record(key, ok, ping, now)
	if key == "" {
		return
	}
	c.updateHint(s, network, group, ok && c.quality[key].healthy(), now)
}

func (c *Core) updateHint(s *Server, network, group string, remember bool, now time.Time) {
	if c.dataDir == "" || network == "" || s == nil || s.fingerprint == "" {
		return
	}
	key := hintBucket(network, group)
	if !remember && c.hints[key].ID != s.fingerprint {
		return
	}
	if c.hints == nil {
		c.hints = startHints{}
	}
	delete(c.hints, key)
	oldest := ""
	for k, h := range c.hints {
		if !h.valid(now) {
			delete(c.hints, k)
			continue
		}
		if oldest == "" || h.Saved < c.hints[oldest].Saved {
			oldest = k
		}
	}
	if remember {
		if len(c.hints) >= 32 {
			delete(c.hints, oldest)
		}
		c.hints[key] = startHint{s.fingerprint, now.UnixMilli()}
	}
	b, err := json.Marshal(c.hints)
	if err != nil {
		return
	}
	name := filepath.Join(c.dataDir, hintFile)
	tmp, err := os.CreateTemp(c.dataDir, ".start-*")
	if err != nil {
		return
	}
	defer os.Remove(tmp.Name())
	_, err = tmp.Write(b)
	if closeErr := tmp.Close(); err == nil && closeErr == nil {
		_ = os.Rename(tmp.Name(), name)
	}
}
