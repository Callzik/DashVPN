package main

import (
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
)

func TestSubscriptionCanRetryAfterSaveFailure(t *testing.T) {
	dir := t.TempDir()
	p := LoadPrefs(dir)
	// A directory in place of the temporary file forces a write failure on both platforms.
	if err := os.Mkdir(p.path+".tmp", 0700); err != nil {
		t.Fatal(err)
	}
	api := (&API{prefs: p, token: "test"}).handler()
	req := httptest.NewRequest("POST", "/api/subs/add", strings.NewReader(`{"url":"http://example.com/sub","allowHttp":true}`))
	req.Header.Set("X-Token", "test")
	w := httptest.NewRecorder()
	api.ServeHTTP(w, req)
	if w.Code != http.StatusInternalServerError || len(p.Get().Subs) != 0 || p.Get().AllowHTTPSubs {
		t.Fatal("failed save acknowledged or mutated settings", w.Code)
	}
	if err := os.Remove(p.path + ".tmp"); err != nil {
		t.Fatal(err)
	}
	if added, err := p.AddSub("http://example.com/sub", true); err != nil || !added {
		t.Fatal("retry failed", err)
	}
	saved := LoadPrefs(dir).Get()
	if len(saved.Subs) != 1 || !saved.AllowHTTPSubs {
		t.Fatal("incomplete settings after restart")
	}
}
