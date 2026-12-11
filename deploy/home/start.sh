#!/bin/sh
set -eu

bundle=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd -P)
if [ "$(id -u)" -ne 0 ]; then exec sudo -- "$bundle/start.sh" "$@"; fi
if [ "$#" -ne 0 ]; then echo "Usage: $0" >&2; exit 2; fi
if ! [ "$bundle/systemd/new-rc.service" -ef /etc/systemd/system/new-rc.service ]; then
    echo "Run $bundle/configure.sh first to register this installation." >&2
    exit 1
fi
systemctl start new-rc.service new-rc-stun.service new-rc-renew.timer
