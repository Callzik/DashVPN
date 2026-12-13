package main

import "time"

// Guarded by Core.mu. The main screen polls once a second. A gap invalidates
// the baseline so that returning from the tray never shows an idle-time average.
type trafficMeter struct {
	source                     *Clash
	at                         time.Time
	down, up, downRate, upRate int64
	busy                       bool
}

func (m *trafficMeter) fresh(cl *Clash, now time.Time) bool {
	return cl != nil && m.source == cl && !m.at.IsZero() && now.Sub(m.at) <= 3*time.Second
}

func (m *trafficMeter) rates(cl *Clash, now time.Time) (int64, int64) {
	if !m.fresh(cl, now) {
		return 0, 0
	}
	return m.downRate, m.upRate
}

func (m *trafficMeter) record(cl *Clash, now time.Time, d, u int64) {
	var dr, ur int64
	if ms := now.Sub(m.at).Milliseconds(); ms > 0 && m.fresh(cl, now) && d >= m.down && u >= m.up {
		dr, ur = (d-m.down)*1000/ms, (u-m.up)*1000/ms
	}
	*m = trafficMeter{source: cl, at: now, down: d, up: u, downRate: dr, upRate: ur}
}

// Only the visible main screen needs the large /connections snapshot.
// Never block status delivery or overlap requests when the core is busy.
func (c *Core) requestTraffic() {
	c.mu.Lock()
	cl, g := c.clash, c.gen
	visible := c.windowVisible
	if cl == nil || c.state != StOn || c.traffic.busy || (c.traffic.source == cl && time.Since(c.traffic.at) < 500*time.Millisecond) {
		c.mu.Unlock()
		return
	}
	c.traffic.busy = true
	c.mu.Unlock()
	if visible != nil && !visible() {
		c.mu.Lock()
		c.traffic = trafficMeter{}
		c.mu.Unlock()
		return
	}
	go func() {
		d, u, ok := cl.Totals()
		c.mu.Lock()
		defer c.mu.Unlock()
		if !ok || c.clash != cl || c.gen != g || c.state != StOn {
			c.traffic = trafficMeter{}
			return
		}
		c.traffic.record(cl, time.Now(), d, u)
	}()
}
