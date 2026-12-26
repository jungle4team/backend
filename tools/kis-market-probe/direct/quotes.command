#!/bin/zsh
set -eu
umask 077
cd "${0:A:h}"
exec /usr/bin/caffeinate -i /usr/bin/python3 -B run.py
