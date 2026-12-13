package main

import (
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"
)

func TestVerifiedRegularReturn(t *testing.T) {
	old, backup := LoadURL, fallbackLoadURL
	defer func() { LoadURL, fallbackLoadURL = old, backup }()
	LoadURL, fallbackLoadURL = "http://primary.test/file", "http://backup.test/file"
	prefs := LoadPrefs(t.TempDir())
	var selected atomic.Value
	selected.Store("lte")
	var writes, downloads atomic.Int32
	var manual atomic.Bool
	api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/proxies/" + GroupNameRegular:
			fmt.Fprint(w, `{"all":["a","b","c"]}`)
		case "/proxies/a/delay":
			fmt.Fprint(w, `{"delay":15}`)
		case "/proxies/b/delay":
			fmt.Fprint(w, `{"delay":25}`)
		case "/proxies/c/delay":
			fmt.Fprint(w, `{"delay":35}`)
		case "/file":
			downloads.Add(1)
			r.Header.Set("Authorization", r.Header.Get("Proxy-Authorization"))
			tag, _, _ := r.BasicAuth()
			if tag != "c" {
				w.WriteHeader(503)
				return
			}
			if manual.Load() {
				prefs.Update(func(d *PrefsData) { d.Pinned = "manual" })
			}
			w.Write(make([]byte, 131072))
		case "/proxies/" + Selector:
			if r.Method == "PUT" {
				var req struct{ Name string }
				if json.NewDecoder(r.Body).Decode(&req) != nil || req.Name != "c" {
					t.Errorf("unexpected selection %q", req.Name)
					return
				}
				selected.Store(req.Name)
				writes.Add(1)
			} else {
				fmt.Fprintf(w, `{"now":%q}`, selected.Load())
			}
		case "/proxies/c":
			fmt.Fprint(w, `{"history":[{"delay":35}]}`)
		default:
			t.Errorf("unexpected path %s", r.URL.Path)
		}
	}))
	defer api.Close()
	c := NewCore(prefs, "", "", "", &Log{})
	c.state, c.hasRegular, c.activeGroup, c.autoTag, c.regularBlocked = StOn, true, GroupNameLTE, "lte", true
	c.clash = &Clash{base: api.URL, hc: api.Client()}
	c.speedPort = api.Listener.Addr().(*net.TCPAddr).Port
	for _, tag := range []string{"a", "b", "c", "lte"} {
		c.byTag[tag] = &Server{Tag: tag, Name: tag}
	}
	tick := func() {
		c.reevaluate(c.gen, "periodic")
		until := time.Now().Add(4 * time.Second)
		for {
			c.mu.Lock()
			busy := c.loadBusy
			c.mu.Unlock()
			if !busy {
				return
			}
			if time.Now().After(until) {
				t.Fatal("load check timeout")
			}
			time.Sleep(time.Millisecond)
		}
	}
	tick()
	tick()
	if downloads.Load() != 4 || writes.Load() != 0 || c.autoTag != "lte" || c.state != StOn {
		t.Fatal("ping alone changed the selector")
	}
	manual.Store(true)
	tick()
	if downloads.Load() != 5 || writes.Load() != 0 || c.autoTag != "lte" {
		t.Fatal("ignored manual selection during transfer")
	}
	prefs.Update(func(d *PrefsData) { d.Pinned = "" })
	manual.Store(false)
	tick()
	if writes.Load() != 1 || c.autoTag != "c" || c.activeGroup != GroupNameRegular || c.regularBlocked || c.lastLoadTag != "c" {
		t.Fatal("verified return failed")
	}
}
