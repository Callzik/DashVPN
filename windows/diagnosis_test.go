package main

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
)

func TestDiagnosis(t *testing.T) {
	for _, tc := range []struct {
		link                        linkState
		domain, ip, calls, expected int
		reason                      string
	}{
		{linkOffline, -1, -1, 2, -1, "не видит"},
		{linkUnknown, 53, -1, 1, 53, "Резервный"},
		{linkOffline, 53, -1, 1, 53, "Резервный"},
		{linkOnline, -1, 44, 2, -1, "DNS"},
		{linkOnline, -1, -1, 2, -1, "туннеля"},
		{linkUnknown, -1, -1, 2, -1, "не подтвердила"},
	} {
		t.Run(tc.reason, func(t *testing.T) {
			calls := 0
			d, msg := investigate(func(target string) int {
				calls++
				if calls == 1 && target == secondaryURL {
					return tc.domain
				}
				if calls == 2 && target == numericURL {
					return tc.ip
				}
				t.Fatalf("unexpected probe %q", target)
				return -1
			}, tc.link)
			if d != tc.expected || calls != tc.calls || !strings.Contains(msg, tc.reason) || strings.Contains(msg, "https://") {
				t.Fatalf("delay %d, calls %d, %s", d, calls, msg)
			}
		})
	}
}

func TestWatchSecondaryKeepsPin(t *testing.T) {
	var backup atomic.Int32
	var primaryOK atomic.Bool
	api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/":
			fmt.Fprint(w, "{}")
		case "/proxies/" + Selector:
			fmt.Fprint(w, `{"now":"s1"}`)
		case "/proxies/s1/delay":
			switch r.URL.Query().Get("url") {
			case TestURL:
				if primaryOK.Load() {
					fmt.Fprint(w, `{"delay":24}`)
				} else {
					http.Error(w, "private-subscription-token", 504)
				}
			case secondaryURL:
				backup.Add(1)
				fmt.Fprint(w, `{"delay":51}`)
			default:
				t.Errorf("unexpected destination %v", r.URL)
			}
		default:
			t.Errorf("unexpected path %s", r.URL.Path)
		}
	}))
	defer api.Close()
	c := NewCore(LoadPrefs(t.TempDir()), "", "", "", &Log{})
	c.clash = &Clash{base: api.URL, hc: api.Client()}
	c.state = StOn
	c.byTag["s1"] = &Server{Tag: "s1", Name: "private-name"}
	for range 3 {
		c.watch(c.gen)
	}
	if c.ping != 51 || c.recovery.misses != 0 || strings.Contains(c.log.Text(), "private") || !strings.Contains(c.log.Text(), "Резервный") {
		t.Fatal(c.log.Text())
	}
	primaryOK.Store(true)
	c.watch(c.gen)
	if backup.Load() != 3 || c.ping != 24 {
		t.Fatal("healthy connection triggered backup")
	}
}
