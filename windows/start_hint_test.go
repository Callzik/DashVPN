package main

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestHintRestart(t *testing.T) {
	dir := t.TempDir()
	file := filepath.Join(dir, hintFile)
	restart := func() *Core { return NewCore(LoadPrefs(dir), dir, "", "", &Log{}) }
	c := restart()
	now := time.Now().Truncate(time.Millisecond)
	group := GroupNameRegular
	a, b := qualityServer("a", "one.example"), qualityServer("b", "two.example")
	moved := qualityServer("changed", "one.example")
	servers := []*Server{b, moved}
	c.recordQuality(a, "wifi", group, true, 75, now)
	c.recordQuality(b, "cell", group, true, 90, now)
	c = restart()
	raw, err := os.ReadFile(file)
	if err != nil {
		t.Fatal(err)
	}
	for _, private := range []string{"wifi", "cell", "example", "password"} {
		if strings.Contains(string(raw), private) {
			t.Fatal("raw data stored")
		}
	}
	get := func(network string, at time.Time) *Server { return c.hints.remembered(servers, network, group, at) }
	if get("wifi", now.Add(23*time.Hour)) != moved || get("cell", now) != b || get("", now) != nil || get("other", now) != nil {
		t.Fatal("incorrect network after restart")
	}
	if get("wifi", now.Add(24*time.Hour)) != nil || get("wifi", now.Add(-time.Millisecond)) != nil {
		t.Fatal("invalid age")
	}
	if c.hints.remembered([]*Server{b}, "wifi", group, now) != nil {
		t.Fatal("removed server reused")
	}
	moved.Group = GroupExcluded
	if get("wifi", now) != nil {
		t.Fatal("disabled server")
	}
	moved.Group = GroupRegular
	moved.Both = true
	if c.hints.remembered(servers, "wifi", GroupNameLTE, now) != nil {
		t.Fatal("wrong group")
	}
	c.recordQuality(b, "wifi", group, false, 0, now)
	if get("wifi", now) != moved {
		t.Fatal("unrelated disconnect")
	}
	c.recordQuality(moved, "wifi", group, false, 0, now)
	c = restart()
	if get("wifi", now) != nil || get("cell", now) != b {
		t.Fatal("disconnect not persisted")
	}
	c.recordQuality(a, "wifi", group, true, 700, now)
	c = restart()
	if get("wifi", now) != nil {
		t.Fatal("slow candidate saved")
	}
	if err := os.WriteFile(file, []byte("{"), 0600); err != nil {
		t.Fatal(err)
	}
	if len(restart().hints) != 0 {
		t.Fatal("corrupt cache")
	}
}
