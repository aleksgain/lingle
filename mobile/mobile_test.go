package mobile

import (
	"encoding/json"
	"io"
	"net/http"
	"strings"
	"testing"
)

func TestStartServesGame(t *testing.T) {
	url, err := Start(t.TempDir(), "Europe/Prague", "ru")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if err := Stop(); err != nil {
			t.Error(err)
		}
	})
	if !strings.HasPrefix(url, "http://127.0.0.1:") {
		t.Fatalf("url = %q, want loopback", url)
	}

	again, err := Start(t.TempDir(), "", "")
	if err != nil || again != url {
		t.Fatalf("second Start = %q, %v; want %q (idempotent)", again, err, url)
	}

	resp, err := http.Get(url + "api/config")
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = resp.Body.Close() }()
	var cfg struct {
		DefaultLang string `json:"defaultLang"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&cfg); err != nil {
		t.Fatal(err)
	}
	if cfg.DefaultLang != "ru" {
		t.Errorf("defaultLang = %q, want ru", cfg.DefaultLang)
	}

	page, err := http.Get(url)
	if err != nil {
		t.Fatal(err)
	}
	body, _ := io.ReadAll(page.Body)
	_ = page.Body.Close()
	if page.StatusCode != http.StatusOK || !strings.Contains(string(body), "<title>Lingle</title>") {
		t.Errorf("GET / = %d, want the web client", page.StatusCode)
	}
	if cc := page.Header.Get("Cache-Control"); cc != "no-cache" {
		t.Errorf("Cache-Control = %q, want no-cache", cc)
	}
}

func TestUnknownLanguageFallsBack(t *testing.T) {
	url, err := Start(t.TempDir(), "Not/AZone", "xx")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = Stop() })
	resp, err := http.Get(url + "api/config")
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = resp.Body.Close() }()
	var cfg struct {
		DefaultLang string `json:"defaultLang"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&cfg); err != nil {
		t.Fatal(err)
	}
	if cfg.DefaultLang == "" || cfg.DefaultLang == "xx" {
		t.Errorf("defaultLang = %q, want a real pack", cfg.DefaultLang)
	}
}
