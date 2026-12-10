#!/bin/bash
set -euo pipefail
umask 077
fail() { echo "Startup refused: $1" >&2; exit 1; }

# This entry point runs only inside the project Compose network namespace.
[[ -f /.dockerenv && -r /sys/fs/cgroup/memory.max ]] || fail "requires the project Docker bridge and cgroup v2"
budget=$(cat /sys/fs/cgroup/memory.max)
[[ "$budget" =~ ^[0-9]+$ && "$budget" -le 500000000 ]] || fail "500 MB group memory ceiling missing"
[[ "$(cat /sys/class/net/eth0/ifindex)" != "$(cat /sys/class/net/eth0/iflink)" ]] || fail "eth0 must be the container veth"
# Kernel token bucket limits service payload, signaling, retransmits and TLS in aggregate.
tc qdisc add dev eth0 root tbf rate 4mbit burst 16kb latency 50ms

base=/run/remote-control
secrets=/run/rtc-input
install -d -m 0755 "$base"
install -d -m 0700 -o turnserver -g turnserver "$base/turn"
install -d -m 0700 -o rc-signaling -g rc-signaling "$base/signal"
chown rc-signaling:rc-signaling /var/lib/remote-control
chmod 0700 /var/lib/remote-control

enroll=''
if [[ -f "$secrets/enrollment" ]]; then enroll=$(cat "$secrets/enrollment"); fi
turn=$(cat "$secrets/turn")
[[ "$turn" =~ ^[A-Za-z0-9_=-]{32,128}$ ]] || fail "supply a random hex or base64url TURN secret"
[[ -z "$enroll" || ( "$enroll" =~ ^[A-Za-z0-9_=-]{32,128}$ && "$enroll" != "$turn" ) ]] || fail "invalid optional legacy enrollment secret"
[[ "$RC_TURN_REALM" =~ ^[A-Za-z0-9.-]+$ ]] || fail "invalid realm"
if [[ "$RC_PUBLISH_IP" != 127.0.0.1 ]]; then
 [[ "$RC_ENABLE_TLS" == 1 && "$RC_ORIGIN" == https://* && -n "$RC_TURN_PUBLIC_IP" ]] || fail "public service needs HTTPS, certificate and explicit TURN address"
else
 export RC_LOOPBACK_PUBLISHED_CONTAINER=1
fi
cfg="$base/turn/turn.conf"
cat /etc/remote-control/coturn.conf > "$cfg"
printf 'realm=%s\nstatic-auth-secret=%s\n' "$RC_TURN_REALM" "$turn" >> "$cfg"
localip=$(ip -4 -o addr show eth0 scope global | awk 'NR==1 {split($4,a,"/");print a[1]}')
[[ -n "$localip" ]] || fail "missing bridge address"
printf 'listening-ip=%s\nrelay-ip=%s\n' "$localip" "$localip" >> "$cfg"
if [[ -n "$RC_TURN_PUBLIC_IP" ]]; then
 [[ "$RC_TURN_PUBLIC_IP" =~ ^[0-9.]+$ ]] || fail "set the public IPv4 address"
 printf 'external-ip=%s/%s\n' "$RC_TURN_PUBLIC_IP" "$localip" >> "$cfg"
fi
if [[ "$RC_ENABLE_TLS" == 1 ]]; then
 for item in fullchain.pem privkey.pem; do
  install -m 0400 -o rc-signaling -g rc-signaling "$secrets/$item" "$base/signal/$item"
  install -m 0400 -o turnserver -g turnserver "$secrets/$item" "$base/turn/$item"
 done
 export RC_TLS_CERT="$base/signal/fullchain.pem" RC_TLS_KEY="$base/signal/privkey.pem"
 printf 'cert=%s/fullchain.pem\npkey=%s/privkey.pem\n' "$base/turn" "$base/turn" >> "$cfg"
else
 echo no-tls >> "$cfg"
fi
chown turnserver:turnserver "$cfg"
drop() { local user="$1"; shift; exec setpriv --reuid="$user" --regid="$user" --clear-groups --inh-caps=-all --ambient-caps=-all --bounding-set=-all -- "$@"; }
RC_ENROLLMENT_TOKEN="$enroll" RC_TURN_SECRET="$turn" drop rc-signaling /usr/local/bin/rc-signaling &
sig=$!
drop turnserver /usr/bin/turnserver -c "$cfg" &
rtc=$!
unset enroll turn
cleanup() { kill "$sig" "$rtc" 2>/dev/null || true; wait "$sig" "$rtc" 2>/dev/null || true; }
trap cleanup EXIT
trap 'exit 0' TERM INT
wait -n "$sig" "$rtc"
exit 1
