package main

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestProfileScope(t *testing.T) {
	const sub = `[{"remarks":"Finland","outbounds":[
 {"type":"trojan","tag":"a","server":"one.example","server_port":443,"password":"test"},
 {"type":"trojan","tag":"b","server":"two.example","server_port":443,"password":"test"}]}]`
	var w, st []string
	list := MergeSubs([]SubEntry{{URL: "https://first.example", Body: sub}, {URL: "https://second.example", Body: sub}}, &w, &st)
	if len(list) != 4 || list[0].Profile != "Finland" || list[0].Name != "Finland #1" {
		t.Fatalf("profile parse: %v %v", list, w)
	}
	pin := "@profile:" + list[0].ProfileID
	if !list[0].inProfile(pin) || !list[1].inProfile(pin) || list[2].inProfile(pin) {
		t.Fatal("mixed subscriptions")
	}
	list[0].Group = GroupLTE
	if list[0].inProfile(pin) || !list[0].inProfile("@lte:"+list[0].ProfileID) {
		t.Fatal("mixed roles")
	}
	list[0].Group = GroupExcluded
	if list[0].inProfile(pin) || list[0].inProfile("@lte:"+list[0].ProfileID) {
		t.Fatal("included disabled member")
	}
}

func TestProfileChoice(t *testing.T) {
	const pin = "@profile:fi"
	choices := make(chan string, 3)
	choice := func() string {
		select {
		case name := <-choices:
			return name
		default:
			return ""
		}
	}
	api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/proxies/a/delay":
			fmt.Fprint(w, `{"delay":98}`)
		case "/proxies/b/delay":
			fmt.Fprint(w, `{"delay":40}`)
		case "/proxies/" + Selector:
			var req struct{ Name string }
			if r.Method != "PUT" || json.NewDecoder(r.Body).Decode(&req) != nil {
				t.Errorf("unexpected selection")
				return
			}
			choices <- req.Name
		default:
			t.Errorf("unexpected path %s", r.URL.Path)
		}
	}))
	defer api.Close()
	prefs := LoadPrefs(t.TempDir())
	prefs.Update(func(d *PrefsData) { d.Pinned = pin })
	c := NewCore(prefs, "", "", "", &Log{})
	c.clash = &Clash{base: api.URL, hc: api.Client()}
	c.servers = []*Server{{Tag: "a", ProfileID: "fi"}, {Tag: "b", ProfileID: "fi"}, {Tag: "c", ProfileID: "other"}, {Tag: "d", ProfileID: "fi", Group: GroupExcluded}}
	if !c.applyPin(pin) || choice() != "b" {
		t.Fatal("should pick fastest in profile")
	}
	if !c.selectProfile(c.clash, pin, "b") || choice() != "a" {
		t.Fatal("should replace failed server inside profile")
	}
	c.freeze("b")
	if c.selectProfile(c.clash, pin, "a") || choice() != "" {
		t.Fatal("returned to stalled member on ping failure")
	}
}
