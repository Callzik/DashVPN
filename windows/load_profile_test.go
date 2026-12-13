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

// A successful delay must not mask repeated failed downloads in a pinned profile.
func TestPinnedLoadFailover(t *testing.T) {
	const pin = "@lte:fi"
	prefs := LoadPrefs(t.TempDir())
	prefs.Update(func(d *PrefsData) { d.Pinned = pin })
	old, backup := LoadURL, fallbackLoadURL
	defer func() { LoadURL, fallbackLoadURL = old, backup }()
	LoadURL, fallbackLoadURL = "http://primary.test/file", "http://backup.test/file"
	var selected atomic.Value
	selected.Store("a")
	var probes atomic.Int32
	api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/file":
			probes.Add(1)
			r.Header.Set("Authorization", r.Header.Get("Proxy-Authorization"))
			tag, _, _ := r.BasicAuth()
			switch tag {
			case "a":
				w.WriteHeader(503)
			case "b":
				w.Write(make([]byte, 131072))
			default:
				t.Errorf("unexpected probe %q", tag)
				w.WriteHeader(503)
			}
		case "/proxies/a/delay":
			fmt.Fprint(w, `{"delay":18}`)
		case "/proxies/" + Selector:
			if r.Method == "PUT" {
				var req struct{ Name string }
				if json.NewDecoder(r.Body).Decode(&req) != nil || req.Name != "b" {
					t.Errorf("unexpected selection %q", req.Name)
					return
				}
				selected.Store(req.Name)
			} else {
				fmt.Fprintf(w, `{"now":%q}`, selected.Load())
			}
		case "/proxies":
			fmt.Fprint(w, `{"proxies":{"other":{"history":[{"delay":1}]},"off":{"history":[{"delay":2}]},"regular":{"history":[{"delay":3}]}}}`)
		case "/proxies/b":
			fmt.Fprint(w, `{}`)
		case "/connections":
		default:
			t.Errorf("unexpected path %s", r.URL.Path)
		}
	}))
	defer api.Close()
	c := NewCore(prefs, "", "", "", &Log{})
	c.state = StOn
	c.clash = &Clash{base: api.URL, hc: api.Client()}
	c.speedPort = api.Listener.Addr().(*net.TCPAddr).Port
	c.servers = []*Server{{Tag: "a", ProfileID: "fi", Both: true}, {Tag: "other", ProfileID: "other", Group: GroupLTE}, {Tag: "off", ProfileID: "fi", Group: GroupExcluded}, {Tag: "regular", ProfileID: "fi"}, {Tag: "b", ProfileID: "fi", Group: GroupLTE}}
	c.byTag = map[string]*Server{}
	for _, s := range c.servers {
		c.byTag[s.Tag] = s
	}
	tick := func() {
		c.watchPinned(c.gen, c.clash, "a")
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
	prefs.Update(func(d *PrefsData) { d.Pinned = "manual" })
	tick()
	if probes.Load() != 0 {
		t.Fatal("manual server was probed")
	}
	prefs.Update(func(d *PrefsData) { d.Pinned = pin })
	tick()
	if selected.Load() != "a" || probes.Load() != 2 {
		t.Fatal("first failure must not switch")
	}
	tick()
	if selected.Load() != "b" || probes.Load() != 5 || c.autoTag != "" || prefs.Get().Pinned != pin || !c.frozenNow()["a"] {
		t.Fatalf("profile failover failed: %s", c.log.Text())
	}
	c.maybeLoadCheck(c.gen, "b")
	c.mu.Lock()
	busy := c.loadBusy
	c.mu.Unlock()
	if busy {
		t.Fatal("repeated successful spare download")
	}
}
