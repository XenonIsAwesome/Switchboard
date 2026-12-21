# switchboard-server: one static binary (pure-Go SQLite, no cgo).
FROM golang:1.26-alpine AS build
WORKDIR /src
COPY server/go.mod server/go.sum ./
RUN go mod download
COPY server/ ./
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /out/switchboard-server .

FROM alpine:3.21
RUN adduser -D -u 10001 switchboard && mkdir /data && chown switchboard /data
COPY --from=build /out/switchboard-server /usr/local/bin/switchboard-server
COPY deploy/server/docker-entrypoint.sh /usr/local/bin/docker-entrypoint.sh
USER switchboard
ENV SB_DATA_DIR=/data SB_LISTEN=0.0.0.0:8080 SB_BEHIND_PROXY=true
VOLUME /data
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=3s CMD wget -qO- http://127.0.0.1:8080/healthz || exit 1
ENTRYPOINT ["docker-entrypoint.sh"]
CMD ["run", "-config", "/etc/switchboard/server.toml"]
