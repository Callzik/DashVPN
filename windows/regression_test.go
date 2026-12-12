package main

import (
	"net"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

func TestRegressionServerChange(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(503) }))
	defer srv.Close()
	prev, backup := LoadURL, fallbackLoadURL
	defer func() { LoadURL, fallbackLoadURL = prev, backup }()
	LoadURL, fallbackLoadURL = "http://primary.test/file", "http://backup.test/file"
	c := NewCore(LoadPrefs(t.TempDir()), "", "", "", &Log{})
	c.state = StOn
	c.clash = &Clash{base: srv.URL, hc: srv.Client()}
	c.speedPort = srv.Listener.Addr().(*net.TCPAddr).Port
	for _, tag := range []string{"srv1", "srv2"} {
		c.maybeLoadCheck(c.gen, tag)
		deadline := time.Now().Add(3 * time.Second)
		for {
			c.mu.Lock()
			busy := c.loadBusy
			c.mu.Unlock()
			if !busy {
				break
			}
			if time.Now().After(deadline) {
				t.Fatal("timeout")
			}
			time.Sleep(time.Millisecond)
		}
	}
	t.Log(c.log.Text())
	if c.frozenNow()["srv2"] {
		t.Error("srv2 was frozen after just one failed check")
	}
}

func TestRegressionInterruptedDownload(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Length", "131072")
		w.Write(make([]byte, 110*1024))
	}))
	defer srv.Close()
	prev, backup := LoadURL, fallbackLoadURL
	defer func() { LoadURL, fallbackLoadURL = prev, backup }()
	LoadURL, fallbackLoadURL = "http://primary.test/file", "http://backup.test/file"
	if LoadOK(srv.Listener.Addr().(*net.TCPAddr).Port, "srv1", "x") {
		t.Error("truncated file passed")
	}
}

func TestRegressionSubscriptionCache(t *testing.T) {
	for _, tc := range []struct{ name, body string }{
		{"html", "<html>Maintenance</html>"},
		{"stub", "trojan://example@127.0.0.1:1#Maintenance"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.Write([]byte(tc.body)) }))
			defer srv.Close()
			p := LoadPrefs(t.TempDir())
			p.Update(func(d *PrefsData) { d.AllowHTTPSubs = true; d.Subs = []string{srv.URL} })
			const saved = "trojan://example@vpn.example.org:443#Location"
			p.SetCache(srv.URL, saved)
			c := NewCore(p, "", "", "", &Log{})
			entries := c.loadSubs([]string{srv.URL})
			t.Log(c.log.Text())
			if got := p.Cache(srv.URL); got != saved {
				t.Errorf("last good cache replaced by %q", got)
			}
			if len(entries) != 1 || entries[0].Body != saved || !entries[0].Stale {
				t.Errorf("expected stale fallback, got %+v", entries)
			}
		})
	}
}

func TestResetProbeStateBeforeReusingTags(t *testing.T) {
	c := &Core{lastLoadTag: "srv1", loadFails: 1, lastLoad: time.Now()}
	c.freeze("srv1")
	c.mu.Lock()
	c.resetProbesLocked()
	c.mu.Unlock()
	if c.lastLoadTag != "" || c.loadFails != 0 || !c.lastLoad.IsZero() || len(c.frozenNow()) != 0 {
		t.Fatal("probe state survived restart")
	}
}
