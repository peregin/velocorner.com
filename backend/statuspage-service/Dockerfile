FROM golang:1.25-alpine AS build
WORKDIR /src
COPY go.mod ./
COPY cmd ./cmd
RUN CGO_ENABLED=0 go build -trimpath -o /status ./cmd/status

FROM alpine:3.23
RUN apk add --no-cache ca-certificates
COPY --from=build /status /usr/local/bin/status
COPY targets.json /etc/status/targets.json
USER 65532:65532
EXPOSE 8080
ENTRYPOINT ["/usr/local/bin/status", "-config", "/etc/status/targets.json"]
