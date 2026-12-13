package main

import (
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"reflect"
	"sync/atomic"
	"testing"
)

// All traffic is local. The first CONNECT fails; the next reaches a real TLS panel.
func TestSubscriptionBackup(t *testing.T) {
	const body = "trojan://test@one.example:443#Working"
	var denied atomic.Bool
	var requests, attempts atomic.Int32
	panel := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests.Add(1)
		if r.Header.Get("Proxy-Authorization") != "" || r.Header.Get("x-hwid") == "" {
			t.Error("wrong panel headers")
		}
		if denied.Load() {
			w.WriteHeader(401)
			return
		}
		w.Header().Set("profile-title", "Fresh")
		w.Header().Set("subscription-userinfo", "total=42")
		fmt.Fprint(w, body)
	}))
	defer panel.Close()
	old := httpDirect
	httpDirect = panel.Client()
	defer func() { httpDirect = old }()
	proxy := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		attempts.Add(1)
		r.Header.Set("Authorization", r.Header.Get("Proxy-Authorization"))
		tag, pass, _ := r.BasicAuth()
		if r.Method != "CONNECT" || pass != "local" || r.Host != panel.Listener.Addr().String() {
			t.Error("unexpected proxy request")
			w.WriteHeader(400)
			return
		}
		if tag == "a" {
			w.WriteHeader(502)
			return
		}
		if tag != "b" {
			t.Errorf("unexpected tag %q", tag)
			w.WriteHeader(500)
			return
		}
		up, err := net.Dial("tcp", panel.Listener.Addr().String())
		if err != nil {
			t.Error(err)
			return
		}
		defer up.Close()
		down, _, err := w.(http.Hijacker).Hijack()
		if err != nil {
			t.Error(err)
			return
		}
		defer down.Close()
		fmt.Fprint(down, "HTTP/1.1 200 OK\r\n\r\n")
		go io.Copy(up, down)
		io.Copy(down, up)
	}))
	defer proxy.Close()
	api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != "GET" {
			t.Error("selector changed")
		}
		switch r.URL.Path {
		case "/proxies/" + Selector:
			fmt.Fprintf(w, `{"now":%q}`, GroupNameLTE)
		case "/proxies/" + GroupNameLTE:
			fmt.Fprint(w, `{"now":"a","all":["a","disabled","cold","b","c","d"]}`)
		case "/proxies":
			fmt.Fprint(w, `{"proxies":{"b":{"history":[{"delay":18}]},"cold":{"history":[{"delay":1}]}}}`)
		default:
			t.Error(r.URL.Path)
		}
	}))
	defer api.Close()
	p := LoadPrefs(t.TempDir())
	p.Update(func(d *PrefsData) { d.Subs = []string{panel.URL} })
	c := NewCore(p, "", "", "", &Log{})
	c.state = StOn
	c.activeGroup = GroupNameLTE
	c.speedPort = proxy.Listener.Addr().(*net.TCPAddr).Port
	c.clash = &Clash{base: api.URL, secret: "local", hc: api.Client()}
	for _, tag := range []string{"a", "b", "c", "d", "cold"} {
		c.byTag[tag] = &Server{Tag: tag, Group: GroupLTE, ProfileID: "fi"}
	}
	c.byTag["disabled"] = &Server{Group: GroupExcluded}
	c.byTag["c"].ProfileID = "other"
	c.freeze("cold")
	routes := c.subscriptionRoutes()
	if !routes.restricted || !reflect.DeepEqual(routes.tags, []string{"a", "b", "c"}) {
		t.Fatalf("routes %v", routes.tags)
	}
	p.Update(func(d *PrefsData) { d.Pinned = "@lte:fi" })
	if tags := c.subscriptionRoutes().tags; !reflect.DeepEqual(tags, []string{"a", "b", "d"}) {
		t.Fatalf("profile %v", tags)
	}
	entries := c.loadSubs([]string{panel.URL})
	if len(entries) != 1 || entries[0].Stale || entries[0].Body != body || p.Cache(panel.URL) != body || p.Get().Infos[panel.URL] != "total=42" || attempts.Load() != 2 || requests.Load() != 1 {
		t.Fatalf("backup failed %v %s", entries, c.log.Text())
	}
	denied.Store(true)
	entries = c.loadSubs([]string{panel.URL})
	if len(entries) != 1 || !entries[0].Stale || entries[0].Body != body || attempts.Load() != 4 || requests.Load() != 2 {
		t.Fatal("401 should stop retries and preserve cache")
	}
	c.gen++
	if _, _, _, err := c.fetchRoutes(panel.URL, routes); err == nil || attempts.Load() != 4 {
		t.Fatal("used stale tunnel")
	}
}
