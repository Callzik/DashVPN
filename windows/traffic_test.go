package main

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"
)

func TestTrafficBaseline(t *testing.T) {
	var m trafficMeter
	c := &Clash{}
	now := time.Now()
	m.record(c, now, 100, 100)
	m.record(c, now.Add(2*time.Second), 300, 200)
	if m.downRate != 100 || m.upRate != 50 {
		t.Fatal("incorrect elapsed rate")
	}
	if d, u := m.rates(c, now.Add(6*time.Second)); d != 0 || u != 0 {
		t.Fatal("stale")
	}
	m.record(c, now.Add(8*time.Second), 2000, 4000)
	if m.downRate != 0 || m.upRate != 0 {
		t.Fatal("resumed without a reset")
	}
	m.record(&Clash{}, now.Add(9*time.Second), 3000, 5000)
	if m.downRate != 0 || m.upRate != 0 {
		t.Fatal("new core inherited old totals")
	}
}

func TestTrafficWhenVisible(t *testing.T) {
	var count atomic.Int32
	api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		count.Add(1)
		fmt.Fprint(w, `{"connections":[],"uploadTotal":251,"downloadTotal":400}`)
	}))
	defer api.Close()
	c := NewCore(LoadPrefs(t.TempDir()), "", "", "", &Log{})
	c.clash = &Clash{base: api.URL, hc: api.Client()}
	c.state = StOn
	visible := false
	c.windowVisible = func() bool { return visible }
	c.requestTraffic()
	if c.traffic.busy || count.Load() != 0 {
		t.Fatal("tray poll")
	}
	visible = true
	c.requestTraffic()
	c.requestTraffic()
	deadline := time.Now().Add(3 * time.Second)
	for {
		c.mu.Lock()
		m := c.traffic
		c.mu.Unlock()
		if !m.busy {
			if count.Load() != 1 || m.up != 251 {
				t.Fatal("unexpected sample", count.Load(), m.up)
			}
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("timeout")
		}
		time.Sleep(time.Millisecond)
	}
}

func TestStartupFastResponse(t *testing.T) {
	tail := make(chan struct{})
	api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/proxies/group":
			fmt.Fprint(w, `{"all":["fast","slow"]}`)
		case "/proxies/fast/delay":
			fmt.Fprint(w, `{"delay":95}`)
		case "/proxies/slow/delay":
			<-tail
			fmt.Fprint(w, `{"delay":700}`)
		default:
			t.Errorf("unexpected %s", r.URL.Path)
		}
	}))
	defer api.Close()
	cl := Clash{base: api.URL, hc: api.Client()}
	done := make(chan map[string]int, 1)
	start := time.Now()
	early := cl.TestGroupQuick("group", 5000, 1500*time.Millisecond, func(m map[string]int) { done <- m })
	elapsed := time.Since(start)
	close(tail)
	if early["fast"] != 95 || len(early) != 1 || elapsed < 300*time.Millisecond || elapsed >= 1400*time.Millisecond {
		t.Fatal(early, elapsed)
	}
	t.Log("first group result", elapsed)
	select {
	case m := <-done:
		if len(m) != 2 || m["slow"] != 700 {
			t.Fatal("lost late result")
		}
	case <-time.After(3 * time.Second):
		t.Fatal("timeout")
	}
}
