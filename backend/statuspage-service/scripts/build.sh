#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
go test ./...
go build -o bin/status ./cmd/status
