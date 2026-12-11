#!/bin/sh
set -eu

systemctl --no-pager show -p Id -p ActiveState -p SubState -p UnitFileState -p FragmentPath \
    new-rc.service new-rc-stun.service new-rc-renew.timer
systemctl --no-pager list-timers --all new-rc-renew.timer
