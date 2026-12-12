package main

import (
	"encoding/json"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestDNSFilterSettings(t *testing.T) {
	dir := t.TempDir()
	p := LoadPrefs(dir)
	if p.Get().DNSFilter {
		t.Fatal("filter must be opt-in")
	}
	a := API{prefs: p, core: NewCore(p, "", "", "", &Log{}), token: "test"}
	h := a.handler()
	for _, v := range []bool{true, false} {
		body, _ := json.Marshal(map[string]bool{"dnsFilter": v})
		req := httptest.NewRequest("POST", "/api/settings", strings.NewReader(string(body)))
		req.Header.Set("X-Token", a.token)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, req)
		if w.Code != 200 || LoadPrefs(dir).Get().DNSFilter != v {
			t.Fatal("setting not persisted", w.Body)
		}
		req = httptest.NewRequest("GET", "/api/subs", nil)
		req.Header.Set("X-Token", a.token)
		w = httptest.NewRecorder()
		h.ServeHTTP(w, req)
		var settings map[string]any
		if json.Unmarshal(w.Body.Bytes(), &settings) != nil || settings["dnsFilter"] != v {
			t.Fatal("incorrect settings", w.Body)
		}
	}
}

func TestDNSFilterRules(t *testing.T) {
	dir := t.TempDir()
	if err := extractRules(dir); err != nil {
		t.Fatal(err)
	}
	if b, err := os.ReadFile(filepath.Join(dir, "ads.srs")); err != nil || len(b) == 0 {
		t.Fatal("missing filter")
	}
	opt := BuildOptions{RuleDir: dir, DirectSites: []string{"allow.doubleclick.net"}, RuDirect: true, BlockedVPN: true}
	servers := []*Server{{Tag: "s1", Outbound: obj{"type": "direct", "tag": "s1"}}}
	build := func() string {
		cfg, err := BuildSingBox(servers, opt)
		if err != nil {
			t.Fatal(err)
		}
		return cfg
	}
	off := build()
	if strings.Contains(off, "ads.srs") || strings.Contains(off, "NXDOMAIN") {
		t.Fatal("filter enabled by default")
	}
	opt.DNSFilter = true
	on := build()
	var cfg struct {
		DNS struct {
			Rules []struct {
				Server, Action, Rcode string
				RuleSet               []string `json:"rule_set"`
			}
		}
	}
	if err := json.Unmarshal([]byte(on), &cfg); err != nil {
		t.Fatal(err)
	}
	rules := cfg.DNS.Rules
	if len(rules) < 3 || rules[0].Server != "dns-direct" || rules[1].Action != "predefined" || rules[1].Rcode != "NXDOMAIN" || strings.Join(rules[1].RuleSet, ",") != "ads" || strings.Join(rules[2].RuleSet, ",") != "ru-inside" || !strings.Contains(on, "ads.srs") {
		t.Fatal("DNS precedence", rules)
	}
	opt.DNSFilter = false
	if build() != off {
		t.Fatal("toggle off")
	}
}
