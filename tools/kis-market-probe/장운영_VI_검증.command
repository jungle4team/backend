#!/bin/zsh
cd "$(dirname "$0")" || exit 1
echo 'KIS 실전 시세 전용 · 다른 한투 WebSocket 수집기가 중지되어 있어야 합니다.'
exec /usr/bin/caffeinate -i python3 probe.py --live
