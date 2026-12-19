package main

import (
	"context"
	"io"
	"log/slog"
	"net/http"
	"strings"
	"sync"
	"time"
)

type target struct {
	Name     string `json:"name"`
	URL      string `json:"url"`
	Contains string `json:"contains,omitempty"`
}

type result struct {
	Name       string     `json:"name"`
	Status     string     `json:"status"`
	CheckedAt  *time.Time `json:"checked_at,omitempty"`
	LatencyMS  int64      `json:"latency_ms"`
	StatusCode int        `json:"status_code,omitempty"`
}

type monitor struct {
	targets []target
	client  *http.Client
	mu      sync.RWMutex
	results []result
}

func newMonitor(targets []target, timeout time.Duration) *monitor {
	results := make([]result, len(targets))
	for i, target := range targets {
		results[i] = result{Name: target.Name, Status: "unknown"}
	}
	return &monitor{targets: targets, results: results, client: &http.Client{
		Timeout:       timeout,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}}
}

func (m *monitor) check(ctx context.Context, target target) result {
	start := time.Now()
	r := result{Name: target.Name, Status: "down"}
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, target.URL, nil)
	if err == nil {
		var response *http.Response
		response, err = m.client.Do(request)
		if err == nil {
			defer response.Body.Close()
			r.StatusCode = response.StatusCode
			if response.StatusCode >= 200 && response.StatusCode < 300 {
				// shortcut: inspect the first 64 KiB, use a dedicated health endpoint for larger responses.
				body, readErr := io.ReadAll(io.LimitReader(response.Body, 64<<10))
				err = readErr
				if err == nil && strings.Contains(string(body), target.Contains) {
					r.Status = "up"
				}
			}
		}
	}
	if err != nil && ctx.Err() == nil {
		slog.Warn("probe failed", "target", target.Name, "error", err)
	}
	checked := time.Now().UTC()
	r.CheckedAt = &checked
	r.LatencyMS = time.Since(start).Milliseconds()
	return r
}

func (m *monitor) checkAll(ctx context.Context) {
	var wg sync.WaitGroup
	for i, target := range m.targets {
		wg.Add(1)
		go func() {
			defer wg.Done()
			next := m.check(ctx, target)
			if ctx.Err() != nil {
				return
			}
			m.mu.Lock()
			previous := m.results[i].Status
			m.results[i] = next
			m.mu.Unlock()
			if previous != next.Status {
				slog.Info("status changed", "target", target.Name, "from", previous, "to", next.Status, "http_status", next.StatusCode)
			}
		}()
	}
	wg.Wait()
}

func (m *monitor) snapshot() []result {
	m.mu.RLock()
	defer m.mu.RUnlock()
	return append([]result(nil), m.results...)
}

func (m *monitor) run(ctx context.Context, interval time.Duration) {
	ticker := time.NewTicker(interval)
	defer ticker.Stop()
	for {
		m.checkAll(ctx)
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}
