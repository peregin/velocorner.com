package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"html/template"
	"io"
	"log/slog"
	"net/http"
	"net/url"
	"os"
	"os/signal"
	"syscall"
	"time"
)

func loadTargets(path string) ([]target, error) {
	file, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer file.Close()
	decoder := json.NewDecoder(file)
	decoder.DisallowUnknownFields()
	var targets []target
	if err := decoder.Decode(&targets); err != nil {
		return nil, err
	}
	if err := decoder.Decode(new(any)); err != io.EOF {
		return nil, errors.New("expected one JSON array")
	}
	if len(targets) == 0 {
		return nil, errors.New("at least one target is required")
	}
	names := make(map[string]bool)
	for _, target := range targets {
		parsed, err := url.Parse(target.URL)
		if target.Name == "" || names[target.Name] || err != nil || parsed.Hostname() == "" ||
			(parsed.Scheme != "http" && parsed.Scheme != "https") || parsed.User != nil {
			return nil, fmt.Errorf("invalid or duplicate target %q", target.Name)
		}
		names[target.Name] = true
	}
	return targets, nil
}

var page = template.Must(template.New("status").Parse(`<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<meta http-equiv="refresh" content="30"><title>Service status</title>
<style>body{font:1rem system-ui,sans-serif;max-width:54rem;margin:3rem auto;padding:0 1rem;color:#172b36;background:#f5f7f8}h1{font-size:2rem}ul{padding:0;list-style:none}li{background:white;border:1px solid #dce3e6;border-radius:.6rem;padding:1rem;margin:.7rem 0}strong{display:block}.up{color:#156947}.down{color:#a12222}.unknown{color:#51636b}small{display:block;color:#51636b;margin-top:.4rem}</style></head>
<body><h1>Service status</h1><ul>{{range .}}<li><strong>{{.Name}}</strong><span class="{{.Status}}">{{.Status}}</span>{{if .CheckedAt}}<small>Checked {{.CheckedAt.Format "2006-01-02 15:04:05 UTC"}} · {{.LatencyMS}} ms{{if .StatusCode}} · HTTP {{.StatusCode}}{{end}}</small>{{end}}</li>{{end}}</ul></body></html>`))

func handler(m *monitor) http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /{$}", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		w.Header().Set("Cache-Control", "no-store")
		if err := page.Execute(w, m.snapshot()); err != nil {
			slog.Error("render status", "error", err)
		}
	})
	mux.HandleFunc("GET /api/status", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		w.Header().Set("Cache-Control", "no-store")
		if err := json.NewEncoder(w).Encode(m.snapshot()); err != nil {
			slog.Error("write status", "error", err)
		}
	})
	mux.HandleFunc("GET /health", func(w http.ResponseWriter, r *http.Request) {
		w.Write([]byte("ok\n"))
	})
	return mux
}

func run(ctx context.Context) error {
	config := flag.String("config", "targets.json", "JSON file containing monitored endpoints")
	addr := flag.String("listen", ":8080", "HTTP listen address")
	interval := flag.Duration("interval", time.Minute, "interval between check rounds")
	timeout := flag.Duration("timeout", 5*time.Second, "timeout for each HTTP check")
	flag.Parse()
	if *interval <= 0 || *timeout <= 0 || *timeout >= *interval {
		return errors.New("timeout must be positive and shorter than the check interval")
	}
	targets, err := loadTargets(*config)
	if err != nil {
		return fmt.Errorf("load targets: %w", err)
	}
	m := newMonitor(targets, *timeout)
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	go m.run(ctx, *interval)
	server := &http.Server{
		Addr: *addr, Handler: handler(m), ReadHeaderTimeout: 5 * time.Second,
		WriteTimeout: 10 * time.Second, IdleTimeout: time.Minute,
	}
	serverError := make(chan error, 1)
	go func() {
		slog.Info("monitor started", "listen", *addr, "targets", len(targets), "interval", *interval)
		serverError <- server.ListenAndServe()
	}()
	select {
	case err := <-serverError:
		return err
	case <-ctx.Done():
		shutdown, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		return server.Shutdown(shutdown)
	}
}

func main() {
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	if err := run(ctx); err != nil {
		slog.Error("status service failed", "error", err)
		os.Exit(1)
	}
}
