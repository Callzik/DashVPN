package main

import (
	"net/http/httptest"
	"strings"
	"testing"
)

func TestBSMarker(t *testing.T) {
	for name, want := range map[string]int{"Ускорение БС #1 осталось 60 ГБ": GroupLTE, "[бс]": GroupLTE, "🇷🇺 БС #5": GroupLTE, "Бс2": GroupLTE, "Обслуживание": GroupRegular, "Абсолют": GroupRegular, "БСА": GroupRegular, "Авто БС": GroupExcluded} {
		s := &Server{RawName: name}
		classify(s)
		if s.Group != want {
			t.Errorf("%s: got %d", name, s.Group)
		}
	}
}
func TestServerEdit(t *testing.T) {
	dir := t.TempDir()
	p := LoadPrefs(dir)
	c := NewCore(p, "", "", "", &Log{})
	c.servers = []*Server{{Name: "A", ProfileID: "fi"}, {Name: "B", ProfileID: "fi"}, {Name: "C"}}
	p.Update(func(d *PrefsData) { d.Pinned = "@profile:fi" })
	a := API{prefs: p, core: c, token: "test"}
	h := a.handler()
	edit := func(action, targets string, confirm bool, want int) {
		t.Helper()
		extra := ""
		if confirm {
			extra = `,"confirmAll":true`
		}
		r := httptest.NewRequest("POST", "/api/server-edit", strings.NewReader(`{"action":"`+action+`","targets":[`+targets+`]`+extra+`}`))
		r.Header.Set("X-Token", "test")
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		if w.Code != want {
			t.Fatalf("%s %s: %d %s", action, targets, w.Code, w.Body.String())
		}
	}
	const first = `{"name":"A","profileId":"fi"}`
	const group = first + `,{"name":"B","profileId":"fi"}`
	const last = `{"name":"C"}`
	edit("lte", first+","+first, false, 400)
	edit("off", last+`,{"name":"B"}`, false, 400)
	edit("invalid", group, false, 400)
	if d := p.Get(); len(d.Off)+len(d.Roles) != 0 {
		t.Fatal("invalid edit saved")
	}
	edit("lte", first, false, 200)
	if p.Get().Pinned != "@profile:fi" {
		t.Fatal("partial move lost pin")
	}
	edit("lte", group, false, 200)
	if d := LoadPrefs(dir).Get(); d.Pinned != "@lte:fi" || d.Roles["B"] != "lte" || len(d.Roles) != 2 {
		t.Fatal("move not persisted")
	}
	edit("off", group, false, 200)
	if d := p.Get(); d.Pinned != "" || len(d.Off) != 2 {
		t.Fatal("disable profile")
	}
	edit("off", last, false, 400)
	edit("off", last, true, 200)
	edit("on", group, false, 200)
	if d := p.Get(); len(d.Off) != 1 || d.Off[0] != "C" || d.Roles["A"] != "lte" {
		t.Fatal("restore profile")
	}
}
