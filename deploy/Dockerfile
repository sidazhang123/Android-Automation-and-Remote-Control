FROM golang:1.27.5-bookworm AS builder
WORKDIR /src
COPY server/go.mod server/go.sum ./
RUN go mod download
COPY server/ ./
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /signaling .

FROM debian:bookworm-slim
RUN apt-get update && apt-get install -y --no-install-recommends coturn iproute2 util-linux ca-certificates tini && rm -rf /var/lib/apt/lists/* && useradd --system --no-create-home --uid 10001 rc-signaling
COPY --from=builder /signaling /usr/local/bin/rc-signaling
COPY server/THIRD_PARTY_NOTICES.txt /usr/share/doc/rc-signaling/THIRD_PARTY_NOTICES.txt
COPY deploy/entrypoint.sh /usr/local/bin/rc-entrypoint
COPY deploy/coturn.conf /etc/remote-control/coturn.conf
COPY web /srv/remote-control/web
RUN chmod 0755 /usr/local/bin/rc-entrypoint
ENTRYPOINT ["/usr/bin/tini","--","/usr/local/bin/rc-entrypoint"]
