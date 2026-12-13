package main

import (
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"time"
)

// Accessed under Core.mu. Never persisted, and observations expire after 30 minutes.
type qualitySample struct {
	start, loaded, failed     time.Time
	ping, successes, failures int
	mbps                      float64
}

type qualityHistory map[string]*qualitySample

func fingerprint(s *Server) string {
	raw := s.Outbound
	if s.Xray != nil {
		raw = s.Xray
	}
	if raw == nil {
		return ""
	}
	config := map[string]any{}
	for k, v := range raw {
		if k != "tag" {
			config[k] = v
		}
	}
	data, err := json.Marshal([]any{config, s.XrayDeps})
	if err != nil {
		return ""
	}
	return fmt.Sprintf("%x", sha256.Sum256(data))
}

func (s *Server) qualityKey(network, group string) string {
	if s == nil || network == "" || s.fingerprint == "" {
		return ""
	}
	return network + ":" + group + ":" + s.fingerprint
}

func (h *qualityHistory) sample(key string, now time.Time, create bool) *qualitySample {
	if key == "" {
		return nil
	}
	if *h == nil {
		*h = qualityHistory{}
	}
	m := *h
	s := m[key]
	if s != nil && (now.Before(s.start) || now.Sub(s.start) >= 30*time.Minute) {
		delete(m, key)
		s = nil
	}
	if s == nil && create {
		if len(m) >= 128 {
			oldest := ""
			for k, v := range m {
				if oldest == "" || v.start.Before(m[oldest].start) {
					oldest = k
				}
			}
			delete(m, oldest)
		}
		s = &qualitySample{start: now}
		m[key] = s
	}
	return s
}

func (h *qualityHistory) record(key string, ok bool, ping int, now time.Time) {
	s := h.sample(key, now, true)
	if s == nil {
		return
	}
	if ok {
		s.loaded = now
		s.successes++
		s.ping = ping
	} else {
		s.failed = now
		s.failures++
	}
}

func (h *qualityHistory) interval(key string, now time.Time) time.Duration {
	s := h.sample(key, now, false)
	if s != nil && s.failures > 0 && now.Sub(s.failed) < 10*time.Minute {
		return 2 * time.Minute
	}
	return loadEvery
}

func (s *Server) eligibleForStart(group string) bool {
	return s.Group != GroupExcluded && ((group == GroupNameLTE && (s.Group == GroupLTE || s.Both)) || (group == GroupNameRegular && s.Group == GroupRegular))
}

func (s *qualitySample) healthy() bool {
	return s.loaded.After(s.failed) && s.failures < s.successes && s.ping <= 500 && !(s.mbps > 0 && s.mbps < 1)
}

func (h *qualityHistory) recent(servers []*Server, network, group string, now time.Time) *Server {
	var best *Server
	var newest time.Time
	for _, server := range servers {
		if !server.eligibleForStart(group) {
			continue
		}
		s := h.sample(server.qualityKey(network, group), now, false)
		if s == nil || !s.loaded.After(newest) || now.Sub(s.loaded) >= 10*time.Minute || !s.healthy() {
			continue
		}
		newest, best = s.loaded, server
	}
	return best
}

func (c *Core) tryRecent(g int, cl *Clash, group string, networkID func() string) bool {
	network := networkID()
	c.mu.Lock()
	candidate := c.quality.recent(c.servers, network, group, time.Now())
	if candidate == nil {
		candidate = c.hints.remembered(c.servers, network, group, time.Now())
	}
	c.mu.Unlock()
	if candidate == nil || c.prefs.Get().Pinned != "" {
		return false
	}
	delay := cl.delay(candidate.Tag, 900, 1200*time.Millisecond)
	if !c.current(g) || c.cl() != cl || network != networkID() || c.prefs.Get().Pinned != "" {
		return false
	}
	if delay <= 0 || delay > 500 {
		c.mu.Lock()
		c.recordQuality(candidate, network, group, false, 0, time.Now())
		c.mu.Unlock()
		return false
	}
	if cl.Select(Selector, candidate.Tag) != nil {
		return false
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.gen != g || c.clash != cl {
		return false
	}
	c.autoTag, c.activeGroup, c.group, c.alive, c.regularBlocked = candidate.Tag, group, group, 1, false
	c.pings[candidate.Tag] = delay
	c.log.Add(fmt.Sprintf("Быстрый старт: %s · %d мс", candidate.Name, delay))
	return true
}

func (c *Core) recordDisconnect(g int, cl *Clash, tag, group string) {
	network := networkID()
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.gen == g && c.clash == cl {
		c.recordQuality(c.byTag[tag], network, group, false, 0, time.Now())
	}
}
