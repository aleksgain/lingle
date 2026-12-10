// Package mobile runs the Lingle server inside the Android app. `gomobile bind`
// turns it into an AAR; the app calls Start and points a WebView at the URL it
// returns. Everything stays on the device: the server listens on loopback only.
package mobile

import (
	"errors"
	"fmt"
	"io/fs"
	"log/slog"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"sync"
	"time"

	// The app passes an IANA zone name, and Android has no zoneinfo where Go
	// looks for it, so the database is embedded.
	_ "time/tzdata"

	"lingle"
	"lingle/internal/pack"
	"lingle/internal/server"
	"lingle/internal/store"
)

// Port is fixed because the web client keeps its preferences in localStorage,
// which is scoped to the origin, port included: a new port on every launch
// would reset the theme and language each time.
const Port = 18321

var (
	mu      sync.Mutex
	httpSrv *http.Server
	db      *store.Store
	baseURL string
)

// Start opens the database in dataDir and serves the game on 127.0.0.1. The
// daily puzzle rolls over at midnight in timezone (an IANA name such as
// "Europe/Prague"; empty or unknown means UTC). lang is the preferred
// language code; if no pack has it, the first pack is used. Start returns the
// base URL, and calling it again while the server runs returns the same URL.
func Start(dataDir, timezone, lang string) (string, error) {
	mu.Lock()
	defer mu.Unlock()
	if httpSrv != nil {
		return baseURL, nil
	}

	logger := slog.New(slog.NewTextHandler(os.Stderr, &slog.HandlerOptions{Level: slog.LevelWarn}))

	loc := time.UTC
	if timezone != "" {
		if l, err := time.LoadLocation(timezone); err == nil {
			loc = l
		} else {
			logger.Warn("unknown timezone, using UTC", "tz", timezone, "err", err)
		}
	}

	packs, err := pack.Load(lingle.PacksFS, "packs")
	if err != nil {
		return "", err
	}
	staticFS, err := fs.Sub(lingle.WebFS, "web")
	if err != nil {
		return "", err
	}

	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		return "", err
	}
	st, err := store.Open(filepath.Join(dataDir, "lingle.db"))
	if err != nil {
		return "", err
	}

	ln, err := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", Port))
	if err != nil {
		// Something else holds the port. Play on a free one; only the
		// localStorage preferences are lost, not the game or the stats.
		logger.Warn("fixed port busy, using a free one", "port", Port, "err", err)
		if ln, err = net.Listen("tcp", "127.0.0.1:0"); err != nil {
			_ = st.Close()
			return "", err
		}
	}

	srv := &http.Server{
		Handler: server.New(server.Config{
			DefaultLang: lang,
			Location:    loc,
			StaticFS:    staticFS,
			Packs:       packs,
			Store:       st,
			Logger:      logger,
			// No caching: after an app update the WebView must not keep
			// serving the previous version's app.js.
			StaticMaxAge: 0,
		}),
		ReadHeaderTimeout: 10 * time.Second,
	}
	go func() {
		if err := srv.Serve(ln); err != nil && !errors.Is(err, http.ErrServerClosed) {
			logger.Error("server stopped", "err", err)
		}
	}()

	httpSrv, db = srv, st
	baseURL = fmt.Sprintf("http://127.0.0.1:%d/", ln.Addr().(*net.TCPAddr).Port)
	return baseURL, nil
}

// Stop shuts the server down and closes the database. Start may be called
// again afterwards.
func Stop() error {
	mu.Lock()
	defer mu.Unlock()
	if httpSrv == nil {
		return nil
	}
	err := errors.Join(httpSrv.Close(), db.Close())
	httpSrv, db, baseURL = nil, nil, ""
	return err
}
