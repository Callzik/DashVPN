package main

import (
	"fmt"
	"strings"
	"time"
)

// frozenNow: servers that failed the load check recently.
func (c *Core) frozenNow() map[string]bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	out := map[string]bool{}
	for t, until := range c.frozen {
		if time.Now().Before(until) {
			out[t] = true
		} else {
			delete(c.frozen, t)
		}
	}
	return out
}

func (c *Core) freeze(tag string) {
	c.mu.Lock()
	if c.frozen == nil {
		c.frozen = map[string]time.Time{}
	}
	c.frozen[tag] = time.Now().Add(frozenFor)
	c.mu.Unlock()
}

func (c *Core) clearFrozen() {
	c.mu.Lock()
	c.resetProbesLocked()
	c.mu.Unlock()
}

func (c *Core) resetProbesLocked() {
	if c.pendingRetry != nil {
		c.pendingRetry.Stop()
		c.pendingRetry = nil
	}
	c.failedRegular = nil
	c.lastNetwork = networkID()
	c.recovery = recoveryPolicy{}
	c.pings = map[string]int{}
	c.lastFasterCheck = time.Time{}
	c.frozen, c.loadFails, c.lastLoad, c.lastLoadTag = nil, 0, time.Time{}, ""
}

// maybeLoadCheck is called by the watchdog after the server in use answered (a manual pin is left alone).
// Every few minutes, and right after the server changes, a small file has to come through it in full. After two
// failures in a row the server is left out for a while and traffic moves to the best server that passes the
// same check.
func (c *Core) maybeLoadCheck(g int, tag string) {
	pin := c.prefs.Get().Pinned
	network := networkID()
	c.mu.Lock()
	if c.lastNetwork != network && c.gen == g {
		c.resetProbesLocked()
		c.lastNetwork = network
	}
	group, delay := c.activeGroup, c.ping
	if pin != "" {
		if current := c.byTag[tag]; current == nil || !current.inProfile(pin) {
			c.mu.Unlock()
			return
		}
		group = GroupNameRegular
		if strings.HasPrefix(pin, "@lte:") {
			group = GroupNameLTE
		}
	}
	key := c.byTag[tag].qualityKey(network, group)
	port := c.speedPort
	ok := c.gen == g && c.state == StOn && !c.loadBusy && !c.speedBusy && port > 0 &&
		(tag != c.lastLoadTag || c.loadFails > 0 || time.Since(c.lastLoad) > c.quality.interval(key, time.Now()))
	if ok {
		if tag != c.lastLoadTag {
			c.loadFails = 0
		}
		c.loadBusy, c.lastLoad, c.lastLoadTag = true, time.Now(), tag
	}
	c.mu.Unlock()
	if ok {
		go c.loadCheck(g, port, group, tag, network, pin, delay)
	}
}

func (c *Core) loadCheck(g, port int, group, tag, network, pin string, delay int) {
	defer func() {
		c.mu.Lock()
		c.loadBusy = false
		c.mu.Unlock()
	}()
	cl := c.cl()
	if cl == nil {
		return
	}
	name := c.nameOf(tag)
	// urltest can return to a stalled server because it still answers pings.
	if !c.frozenNow()[tag] {
		loaded := LoadOK(port, tag, cl.secret)
		if network != networkID() || c.prefs.Get().Pinned != pin {
			return
		}
		c.mu.Lock()
		if c.gen != g || c.clash != cl || c.lastLoadTag != tag || c.state != StOn {
			c.mu.Unlock()
			return
		}
		c.recordQuality(c.byTag[tag], network, group, loaded, delay, time.Now())
		if loaded {
			c.loadFails = 0
			c.mu.Unlock()
			return
		}
		c.loadFails++
		fails := c.loadFails
		if fails >= 2 {
			c.loadFails = 0
		}
		c.mu.Unlock()
		c.log.Add(fmt.Sprintf("Сервер %s отвечает, но обе проверки загрузки не прошли (%d)", name, fails))
		if fails < 2 {
			return
		}
		c.freeze(tag)
	}
	best := ""
	var members []string
	if pin == "" {
		members = cl.Members(group)
	} else {
		c.mu.Lock()
		for _, s := range c.servers {
			if s.inProfile(pin) {
				members = append(members, s.Tag)
			}
		}
		c.mu.Unlock()
	}
	skip := c.frozenNow()
	skip[tag] = true
	for _, t := range spares(members, cl.Delays(), skip) {
		if !c.current(g) || network != networkID() || c.prefs.Get().Pinned != pin {
			return
		}
		passed := LoadOK(port, t, cl.secret)
		if network != networkID() || c.prefs.Get().Pinned != pin {
			return
		}
		c.mu.Lock()
		valid := c.gen == g && c.clash == cl && c.lastLoadTag == tag && c.state == StOn
		if valid && !passed {
			c.recordQuality(c.byTag[t], network, group, false, 0, time.Now())
		}
		c.mu.Unlock()
		if !valid {
			return
		}
		if passed {
			best = t
			break
		}
		c.freeze(t)
		c.log.Add(fmt.Sprintf("Сервер %s тоже не пропускает загрузку", c.nameOf(t)))
	}
	c.mu.Lock()
	inUse := c.autoTag
	still := c.gen == g && c.clash == cl && c.lastLoadTag == tag && c.state == StOn && !c.switching && (pin != "" || c.activeGroup == group)
	c.mu.Unlock()
	if pin != "" {
		inUse = c.pinnedTag()
	} else if c.pinnedTag() != "" {
		return
	} else if inUse == "" {
		inUse = cl.Now(group)
	}
	if !still || network != networkID() || c.prefs.Get().Pinned != pin || inUse != tag || !c.current(g) || c.cl() != cl {
		return
	}
	if best == "" {
		c.showBanner("Сервер "+name+" почти не пропускает трафик, замены не нашлось", 2)
		return
	}
	if cl.Select(Selector, best) != nil {
		return
	}
	c.mu.Lock()
	if c.gen != g || c.clash != cl || c.state != StOn {
		c.mu.Unlock()
		return
	}
	if pin == "" {
		c.autoTag = best
	}
	c.recovery.misses = 0
	// Do not download the same file again on the next watchdog tick.
	c.lastLoadTag, c.lastLoad, c.loadFails = best, time.Now(), 0
	c.recordQuality(c.byTag[best], network, group, true, 0, c.lastLoad)
	c.mu.Unlock()
	cl.CloseAll() // connections stuck on the stalled server: reopen through the new one
	c.refreshStatus()
	c.showBanner(fmt.Sprintf("Сервер %s не прошёл проверку загрузки на двух адресах — переключено на %s", name, c.nameOf(best)), 2)
}
