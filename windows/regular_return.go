package main

import "time"

func regularCandidate(delays map[string]int, frozen map[string]bool, failed map[string]bool) string {
	best, retry := "", ""
	for tag, d := range delays {
		if d <= 0 || frozen[tag] {
			continue
		}
		if retry == "" || d < delays[retry] {
			retry = tag
		}
		if !failed[tag] && (best == "" || d < delays[best]) {
			best = tag
		}
	}
	if best == "" {
		return retry
	}
	return best
}

// The live selector stays untouched until a regular server passes a real transfer.
func (c *Core) checkRegularReturn(g int, cl *Clash, network string) {
	c.mu.Lock()
	if c.loadBusy || c.speedBusy || c.speedPort <= 0 || c.gen != g || c.state != StOn || c.switching || !c.recovery.canOptimize(time.Now()) {
		c.mu.Unlock()
		return
	}
	port, failed := c.speedPort, c.failedRegular
	c.loadBusy = true
	c.mu.Unlock()
	go func() {
		defer func() { c.mu.Lock(); c.loadBusy = false; c.mu.Unlock() }()
		delays := cl.TestGroup(GroupNameRegular, 3500)
		tag := regularCandidate(delays, c.frozenNow(), failed)
		if tag == "" || !c.canReturn(g, cl, network) {
			return
		}
		loaded := LoadOK(port, tag, cl.secret)
		c.evaluationMu.Lock()
		defer c.evaluationMu.Unlock()
		if c.pinnedTag() != "" || !c.canReturn(g, cl, network) {
			return
		}
		now := time.Now()
		c.mu.Lock()
		c.recordQuality(c.byTag[tag], network, GroupNameRegular, loaded, delays[tag], now)
		if !loaded {
			if c.failedRegular == nil || c.failedRegular[tag] {
				c.failedRegular = map[string]bool{}
			}
			c.failedRegular[tag] = true
			c.mu.Unlock()
			c.log.Add("Обычный сервер не прошёл загрузку, остаёмся на резервном")
			return
		}
		c.mu.Unlock()
		if !c.canReturn(g, cl, network) || cl.Select(Selector, tag) != nil {
			return
		}
		c.mu.Lock()
		if c.gen != g || c.clash != cl || c.state != StOn {
			c.mu.Unlock()
			return
		}
		c.autoTag, c.activeGroup, c.regularBlocked = tag, GroupNameRegular, false
		c.failedRegular = nil
		c.lastLoadTag, c.lastLoad, c.loadFails = tag, now, 0
		c.alive, c.recovery.misses = len(delays), 0
		c.mu.Unlock()
		c.refreshStatus()
		c.showBanner("Снова доступны обычные серверы — "+c.nameOf(tag), 1)
	}()
}

func (c *Core) canReturn(g int, cl *Clash, network string) bool {
	if network != networkID() || c.prefs.Get().Pinned != "" {
		return false
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.gen == g && c.clash == cl && c.state == StOn && !c.switching && c.recovery.canOptimize(time.Now()) && c.hasRegular && c.activeGroup == GroupNameLTE
}
