package main

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

type testTransport func(*http.Request) (*http.Response, error)

func (f testTransport) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func TestMonitor(t *testing.T) {
	m := newMonitor([]target{
		{Name: "healthy", URL: "https://example.test/ok", Contains: "ok"},
		{Name: "unavailable", URL: "https://example.test/unavailable"},
		{Name: "redirect", URL: "https://example.test/redirect"},
		{Name: "missing content", URL: "https://example.test/ok", Contains: "healthy"},
		{Name: "timeout", URL: "https://example.test/slow"},
	}, 200*time.Millisecond)
	m.client.Transport = testTransport(func(r *http.Request) (*http.Response, error) {
		response := &http.Response{StatusCode: 200, Body: io.NopCloser(strings.NewReader("ok")), Header: make(http.Header)}
		switch r.URL.Path {
		case "/unavailable":
			response.StatusCode = http.StatusServiceUnavailable
		case "/redirect":
			response.StatusCode = http.StatusFound
			response.Header.Set("Location", "/ok")
		case "/slow":
			<-r.Context().Done()
			return nil, r.Context().Err()
		}
		return response, nil
	})
	for _, r := range m.snapshot() {
		if r.Status != "unknown" {
			t.Fatalf("initial result: %+v", r)
		}
	}
	m.checkAll(context.Background())
	response := httptest.NewRecorder()
	handler(m).ServeHTTP(response, httptest.NewRequest(http.MethodGet, "/api/status", nil))
	var results []result
	if err := json.Unmarshal(response.Body.Bytes(), &results); err != nil {
		t.Fatal(err)
	}
	if len(results) != 5 {
		t.Fatalf("expected 5 results, got %d", len(results))
	}
	for i, expected := range []string{"up", "down", "down", "down", "down"} {
		if results[i].Status != expected || results[i].CheckedAt == nil {
			t.Errorf("unexpected result: %+v, expected %s", results[i], expected)
		}
	}
	if results[1].StatusCode != 503 || results[2].StatusCode != 302 || results[4].StatusCode != 0 {
		t.Fatalf("incorrect HTTP status codes: %+v", results)
	}
	page := httptest.NewRecorder()
	handler(m).ServeHTTP(page, httptest.NewRequest(http.MethodGet, "/", nil))
	if page.Code != 200 {
		t.Fatalf("status page returned %d", page.Code)
	}
}
