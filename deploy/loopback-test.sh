#!/usr/bin/env bash
# Standalone temporary HTTP/WS signaling smoke service. Bind is always IPv4 loopback.
set -euo pipefail
umask 077
project=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)
usage() {
  printf '%s\n' 'Usage: bash deploy/loopback-test.sh [PORT]' \
    'Runs in the foreground. Ctrl+C, SIGTERM or program exit cleans the private test state.'
}
if [[ ${1-} == --help || ${1-} == -h ]]; then usage; exit 0; fi
[[ $# -le 1 && ${1:-18787} =~ ^[1-9][0-9]{3,4}$ ]] || { usage >&2; exit 2; }
port=${1:-18787}
((port >= 1024 && port <= 65535)) || { usage >&2; exit 2; }
[[ $(uname -s) == Linux && $(uname -m) == x86_64 ]] || { echo 'Requires Linux x86_64.' >&2; exit 1; }
for cmd in ss mktemp install; do command -v "$cmd" >/dev/null || { echo "Missing $cmd" >&2; exit 1; }; done
[[ -f "$project/server/bin/rc-signaling-linux-amd64" && -f "$project/web/index.html" ]] || { echo 'Keep deploy, server/bin and web under the same project.' >&2; exit 1; }
listening() { ss -H -lnt "sport = :$port"; }
baseline=$(listening)
if [[ -n "$baseline" ]]; then echo "Port $port is already in use; nothing started." >&2; exit 1; fi
work=$(mktemp -d -- "$project/.rc-loopback-XXXXXXXX")
child=''
stop_and_clean() {
  local status=$? key value child_parent='' remaining
  trap - EXIT INT TERM HUP
  if [[ -n "$child" && -r "/proc/$child/status" ]]; then
    while read -r key value; do
      if [[ $key == PPid: ]]; then child_parent=$value; break; fi
    done < "/proc/$child/status" || true
  fi
  if [[ -n "$child" && "$child_parent" == "$$" ]]; then
    kill -TERM "$child" 2>/dev/null || true
  fi
  if [[ -n "$child" ]]; then wait "$child" 2>/dev/null || true; fi
  # The run directory began empty. Preserve any unexpected entry added during this run.
  rm -f -- "$work/rc-signaling" "$work/server.log" "$work/rc.sqlite" \
    "$work/rc.sqlite-journal" "$work/rc.sqlite-wal" "$work/rc.sqlite-shm"
  if ! rmdir -- "$work"; then
    echo "Unexpected file(s) preserved in $work; inspect before removal." >&2
    exit 1
  fi
  if ! remaining=$(listening); then echo 'Could not verify port release.' >&2; exit 1; fi
  if [[ -n "$remaining" ]]; then
    echo "The project process has ended, but port $port is now in use. Inspect without stopping unrelated processes." >&2
    exit 1
  fi
  echo 'Project process ended, port released and temporary project files removed.'
  exit "$status"
}
trap stop_and_clean EXIT
trap 'exit 0' INT TERM HUP
install -m 0700 -- "$project/server/bin/rc-signaling-linux-amd64" "$work/rc-signaling"
(
  cd "$work"
  export RC_ORIGIN="http://127.0.0.1:$port" RC_LISTEN="127.0.0.1:$port" RC_DATABASE="$work/rc.sqlite" RC_WEB="$project/web"
  unset RC_ENROLLMENT_TOKEN RC_TURN_SECRET RC_TURN_URLS RC_STUN_URLS RC_TLS_CERT RC_TLS_KEY RC_LOOPBACK_PUBLISHED_CONTAINER
  exec "$work/rc-signaling"
) >"$work/server.log" 2>&1 &
child=$!
for ((attempt=0; attempt<50; attempt++)); do
  if ! kill -0 "$child" 2>/dev/null; then echo 'Project process exited during startup.' >&2; exit 1; fi
  if [[ $(ss -H -lntp "sport = :$port") == *"pid=$child,"* ]]; then
    printf 'Ready at http://127.0.0.1:%s/\nPrivate test state: %s\nCtrl+C to stop and clean.\n' "$port" "$work"
    wait "$child"
    exit $?
  fi
  sleep 0.1
done
echo 'Could not verify the expected local process owned the listener.' >&2
exit 1
