#!/bin/zsh
set -eu
umask 077
cd "${0:A:h}"
log="$HOME/Library/Logs/local.kis-market-probe.20261228.log"
stamp=$(TZ=Asia/Seoul /bin/date +%Y%m%d%H%M)
exec > >(/usr/bin/tee -a "$log") 2>&1
if (( stamp < 202612280820 )); then
  echo '장운영·VI 예약 사전 점검 (오프라인)'
  /usr/bin/python3 -B -c 'import probe, requests, websockets; probe.credentials(); print("Preflight OK. Waiting for 2026-12-28 08:20 KST.")'
  exit 0
fi
if (( stamp >= 202612281540 )); then exit 0; fi
/bin/mkdir -p runs
/bin/mkdir runs/.started-20261228-0820 || exit 0
echo "$stamp KST 장운영·VI, 다중 종목·동적 호가 전환·채널 독립 복구·Java A 검증, REST 분봉 중복량 비교 및 시연 녹화 시작"
exec /usr/bin/caffeinate -i /usr/bin/python3 -B -u probe.py --live --until 15:40 --compare-trades --check-overlap --check-p0 --check-recovery --check-java --record-demo --check-freshness
