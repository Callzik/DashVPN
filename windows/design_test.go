package main

import (
	"net/http/httptest"
	"strings"
	"testing"
)

func TestDesignPersistsWithoutChangingSelection(t *testing.T) {
	dir := t.TempDir()
	prefs := LoadPrefs(dir)
	if err := prefs.Update(func(d *PrefsData) { d.Pinned = "Japan" }); err != nil {
		t.Fatal(err)
	}
	handler := (&API{prefs: prefs, token: "test"}).handler()
	for _, name := range []string{"Minimal", "Aurora", "Pro", "invalid"} {
		req := httptest.NewRequest("POST", "/api/design", strings.NewReader(`{"design":"`+name+`"}`))
		req.Header.Set("X-Token", "test")
		w := httptest.NewRecorder()
		handler.ServeHTTP(w, req)
		code, want := 200, name
		if name == "invalid" {
			code, want = 400, "Pro"
		}
		saved := LoadPrefs(dir).Get()
		if w.Code != code || saved.Design != want || saved.Pinned != "Japan" {
			t.Fatalf("setting %q returned %d and saved design %q, server %q", name, w.Code, saved.Design, saved.Pinned)
		}
	}
}
