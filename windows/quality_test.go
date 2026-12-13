package main

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"
)

func qualityServer(tag, host string) *Server {
	s := &Server{Tag: tag, Outbound: obj{"server": host, "type": "trojan", "tag": tag, "password": "test"}}
	s.fingerprint = fingerprint(s)
	return s
}

func TestQualityScope(t *testing.T) {
	var h qualityHistory
	now := time.Now()
	old, other, moved := qualityServer("srv1", "a.example"), qualityServer("srv1", "b.example"), qualityServer("srv2", "a.example")
	list := []*Server{other, moved}
	group := GroupNameRegular
	key := old.qualityKey("wifi", group)
	if key == "" || key != moved.qualityKey("wifi", group) || key == other.qualityKey("wifi", group) {
		t.Fatal("identity depends on position")
	}
	h.sample(key, now, true).mbps = 30
	if h.recent(list, "wifi", group, now) != nil {
		t.Fatal("speed alone is not proof of load")
	}
	h.record(key, true, 60, now)
	if h.recent(list, "wifi", group, now) != moved || h.recent(list, "other", group, now) != nil || h.recent(list, "", group, now) != nil || h.recent(list, "wifi", GroupNameLTE, now) != nil {
		t.Fatal("wrong network or group")
	}
	moved.Group = GroupExcluded
	if h.recent(list, "wifi", group, now) != nil {
		t.Fatal("disabled server")
	}
	moved.Group = GroupRegular
	if h.recent(list, "wifi", group, now.Add(10*time.Minute)) != nil {
		t.Fatal("stale candidate")
	}
	h.record(key, false, 0, now.Add(time.Second))
	if h.recent(list, "wifi", group, now.Add(time.Minute)) != nil || h.interval(key, now.Add(time.Minute)) != 2*time.Minute || h.interval(key, now.Add(12*time.Minute)) != loadEvery {
		t.Fatal("failure handling")
	}
	if h.sample(key, now.Add(30*time.Minute), false) != nil {
		t.Fatal("expired history")
	}
}

func TestFastStart(t *testing.T) {
	var delay, probes, selections atomic.Int32
	api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/proxies/srv2/delay":
			if r.URL.Query().Get("timeout") != "900" {
				t.Error("wrong probe timeout")
			}
			probes.Add(1)
			fmt.Fprintf(w, `{"delay":%d}`, delay.Load())
		case "/proxies/" + Selector:
			selections.Add(1)
		default:
			t.Errorf("unexpected path %s", r.URL.Path)
		}
	}))
	defer api.Close()
	dir := t.TempDir()
	c := NewCore(LoadPrefs(dir), dir, "", "", &Log{})
	s := qualityServer("srv2", "one.example")
	c.recordQuality(s, "test", GroupNameRegular, true, 60, time.Now())
	c = NewCore(LoadPrefs(dir), dir, "", "", &Log{})
	c.state = StConnecting
	c.clash = &Clash{base: api.URL, hc: api.Client()}
	c.servers = []*Server{s}

	try := func() bool { return c.tryRecent(c.gen, c.clash, GroupNameRegular, func() string { return "test" }) }
	c.prefs.Update(func(d *PrefsData) { d.Pinned = "manual" })
	if try() || probes.Load() != 0 {
		t.Fatal("manual pin overridden")
	}
	c.prefs.Update(func(d *PrefsData) { d.Pinned = "" })
	delay.Store(90)
	if !try() || c.autoTag != "srv2" || selections.Load() != 1 {
		t.Fatal("fast start failed")
	}
	delay.Store(650)
	if try() || try() || probes.Load() != 2 || selections.Load() != 1 {
		t.Fatal("slow server not rejected for next attempt")
	}
}
