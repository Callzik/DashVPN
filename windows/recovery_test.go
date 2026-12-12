package main

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"
)

func TestRecoveryPolicy(t *testing.T) {
	var r recoveryPolicy
	if r.miss("a") != 1 || r.miss("b") != 1 || r.miss("b") != 2 {
		t.Fatal("mixed misses")
	}
	now := time.Now()
	r.observe("a", now)
	if !r.canOptimize(now) {
		t.Fatal("first selection")
	}
	r.observe("b", now)
	r.observe("b", now.Add(30*time.Second))
	if r.canOptimize(now.Add(59*time.Second)) || !r.canOptimize(now.Add(time.Minute)) || r.miss("b") != 1 || r.miss("b") != 2 {
		t.Fatal("cooldown")
	}
	if faster(349, 200) || faster(600, 401) || !faster(450, 300) || faster(450, 0) {
		t.Fatal("thresholds")
	}
	for _, seconds := range []time.Duration{5, 10, 20, 30, 30} {
		if r.nextDelay() != seconds*time.Second {
			t.Fatal("backoff")
		}
	}
	c := Core{recovery: r, pings: map[string]int{"a": 42}}
	c.resetProbesLocked()
	if !c.recovery.canOptimize(now) || len(c.pings) != 0 || c.recovery.miss("b") != 1 || c.recovery.nextDelay() != 5*time.Second {
		t.Fatal("network reset")
	}
}

func TestWaitingForPinnedServer(t *testing.T) {
	var online atomic.Bool
	var requests atomic.Int32
	api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests.Add(1)
		switch r.URL.Path {
		case "/":
			fmt.Fprint(w, "{}")
		case "/proxies/" + Selector:
			fmt.Fprint(w, `{"now":"s1"}`)
		case "/proxies/s1/delay":
			if online.Load() {
				fmt.Fprint(w, `{"delay":42}`)
			} else {
				http.Error(w, "offline", 504)
			}
		case "/proxies/s1":
			fmt.Fprint(w, `{"history":[{"delay":42}]}`)
		default:
			t.Errorf("unexpected request %s", r.URL.Path)
		}
	}))
	defer api.Close()
	c := NewCore(LoadPrefs(t.TempDir()), "", "", "", &Log{})
	c.prefs.Update(func(p *PrefsData) { p.Pinned = "manual" })
	c.clash = &Clash{base: api.URL, hc: api.Client()}
	c.state = StWaiting
	c.byTag["s1"] = &Server{Name: "manual", Tag: "s1"}
	c.reevaluate(0, "retry")
	if c.state != StWaiting || c.pendingRetry == nil {
		t.Fatal("false recovery")
	}
	defer c.pendingRetry.Stop()
	online.Store(true)
	c.reevaluate(0, "net")
	if c.state != StOn || c.pendingRetry != nil || c.recovery.retryDelay != 0 || c.prefs.Get().Pinned != "manual" {
		t.Fatal("lost pin or retry still queued")
	}
	n := requests.Load()
	c.reevaluate(0, "retry")
	if requests.Load() != n {
		t.Fatal("stale retry")
	}
}
