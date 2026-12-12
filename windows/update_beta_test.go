package main

import (
	"net/http"
	"net/http/httptest"
	"os"
	"testing"
)

func TestBetaOrdering(t *testing.T) {
	versions := []string{"1.11.6", "1.11.7-beta.1", "1.11.7-beta.2", "1.11.7-beta.10", "1.11.7", "1.12.0-beta.1"}
	for i, a := range versions {
		for j, b := range versions {
			if newer(a, b) != (i > j) {
				t.Errorf("unexpected order %s vs %s", a, b)
			}
		}
	}
}

func TestSignedChannelIsolation(t *testing.T) {
	body, err := os.ReadFile("../version.json")
	if err != nil {
		t.Fatal(err)
	}
	sig, err := os.ReadFile("../version.json.sig")
	if err != nil {
		t.Fatal(err)
	}
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.RequestURI() {
		case "/version.json?ref=main":
			w.Write(body)
		case "/version.json.sig?ref=main":
			w.Write(sig)
		case "/bad.json":
			w.Write(append([]byte(" "), body...))
		case "/bad.json.sig":
			w.Write(sig)
		default:
			http.NotFound(w, r)
		}
	}))
	defer server.Close()
	base := server.URL + "/version.json?ref=main"
	if _, err := readUpdate(server.Client(), base, false); err != nil {
		t.Fatal(err)
	}
	if _, err := readUpdate(server.Client(), base, true); err == nil {
		t.Fatal("stable manifest accepted as beta")
	}
	if _, err := readUpdate(server.Client(), server.URL+"/bad.json", false); err == nil {
		t.Fatal("accepted modified manifest")
	}
}
