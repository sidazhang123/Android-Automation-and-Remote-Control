#!/bin/sh
set -eu
umask 077
[ "$#" = 1 ] || { echo 'Pass a new private directory as the only argument.' >&2; exit 2; }
mkdir -- "$1"
openssl rand -hex 32 > "$1/turn"
echo 'Created the server-only TURN secret in the new private directory.'
