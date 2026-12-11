#!/bin/sh
set -eu

bundle=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd -P)
if [ "$(id -u)" -ne 0 ]; then exec sudo -- "$bundle/stop.sh" "$@"; fi
if [ "$#" -gt 1 ] || { [ "$#" -eq 1 ] && [ "$1" != "--all" ]; }; then
    echo "Usage: $0 [--all]" >&2
    exit 2
fi
if ! [ "$bundle/systemd/new-rc.service" -ef /etc/systemd/system/new-rc.service ]; then
    echo "This directory is not the registered new-rc installation." >&2
    exit 1
fi
if [ "${1-}" = "--all" ]; then
    systemctl stop new-rc-renew.timer
    # Let an in-flight or already queued certificate renewal finish before moving its state.
    while :; do
        jobs=$(systemctl list-jobs --no-pager --no-legend new-rc-renew.service)
        state=$(systemctl show --value -p ActiveState new-rc-renew.service)
        case "$jobs" in
            *new-rc-renew.service*) ;;
            *) case "$state" in inactive|failed) break ;; esac ;;
        esac
        sleep 1
    done
fi
systemctl stop new-rc.service new-rc-stun.service
