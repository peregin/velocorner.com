# Status monitoring service

A Go HTTP uptime monitor for Velocorner, Cooperaid and their supporting services.
It probes configured endpoints concurrently, records their latest status and latency,
and logs changes in availability. It uses only the Go standard library.

## Run locally

Install Go 1.25 or later, then run from this directory:

```sh
go test -race ./...
go run ./cmd/status -listen 127.0.0.1:8080
```

- `http://localhost:8080/` displays the status page.
- `GET /api/status` returns the latest result for each target as JSON.
- `GET /health` indicates that the monitor's HTTP server is running.

The first checks start immediately, with subsequent rounds every minute.
A successful probe requires HTTP 2xx and, when configured, the expected text in
its response body. Redirects, network failures and timeouts are treated as down.

Edit `targets.json` or pass `-config /path/to/targets.json` to monitor different
endpoints. Each entry has a unique `name`, an HTTP(S) `url`, and an optional
`contains` string. `-interval` and `-timeout` accept Go durations such as `30s`
and `5s`. The monitor loads trusted configuration at startup.

## Build and run a container

```sh
docker build -t velocorner-status:local .
docker run --rm -p 127.0.0.1:8080:8080 velocorner-status:local
```

For a custom target configuration, mount the file read-only at
`/etc/status/targets.json`. Host the monitor separately from the services it
checks so that an outage of their host can still be observed. Expose the status
page through a reverse proxy when ready.

The current version stores the latest results in memory. A restart resets them
to unknown until the next check. Historical uptime, alerts and the existing
external Statuspage integration are possible follow-up features.


