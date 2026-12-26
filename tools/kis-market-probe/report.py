"""저장된 공개 시세 필드만으로 재현하는 관측 보고서."""
from collections import Counter, defaultdict
from datetime import datetime
import json
import re
from trades import CHANNELS, comparison, KRX, SECONDARY
from continuity import Observation
from overlap import overlap_report
from recovery import results
import java_trial

M, V = "H0STMKO0", "H0STVIC0"
PHASES = {"110": "장전 동시호가", "112": "장 개시", "121": "종가 동시호가", "129": "장 마감"}


def second(s):
    if not re.fullmatch(r"[0-9]{6}", s):
        return None
    h, m, sec = int(s[:2]), int(s[2:4]), int(s[4:])
    return h*3600+m*60+sec if h < 24 and m < 60 and sec < 60 else None


def event_key(row, day):
    start, end = row["start"], row["end"]
    if (row["day"] != day or not re.fullmatch(r"[0-9A-Z]{6}", row["symbol"])
            or second(start) in (None, 0)):
        return None
    base = (row["symbol"], start, row["kind"])
    if row["state"] == "Y" and end in ("", "0", "000000"):
        return base + ("발동", start)
    if row["state"] == "N" and second(end) not in (None, 0) and end >= start:
        return base + ("해제", end)
    return None


def summarize(path, csv_path=None):
    trades, modes = defaultdict(lambda: {tr: [] for tr in CHANNELS}), set()
    minutes = []
    ack, live, samples = Counter(), set(), defaultdict(list)
    ws, rest, raw_syms = set(), set(), set()
    issues, shapes, other = Counter(), Counter(), Counter()
    vi_start, windows = {}, []
    previous = None
    polls = full = discontinuous = duplicates = bad = 0
    p0 = Observation()
    trials, java = [], []
    config = None
    last = None
    with path.open(encoding="utf-8") as file:
        for line in file:
            try:
                r = json.loads(line)
            except json.JSONDecodeError:
                bad += 1
                continue
            t = datetime.fromisoformat(r["at"])
            last = t
            clock = t.hour*3600 + t.minute*60 + t.second
            g, event = r.get("gen"), r["event"]
            if event == "start":
                config = r
                day, symbols = r["day"], r["symbols"]
            elif not config:
                continue
            elif event == "ack":
                if r["ok"]:
                    ack[r["tr"], r["key"]] += 1
                    live.add((g, r["tr"], r["key"]))
                    if r["tr"] == V and r["key"] == day:
                        vi_start[g] = clock
                else:
                    issues[f"거절 {r['tr']} {r['key']} {r['code']}"] += 1
            elif event == "mode":
                modes.add(r["mode"])
            elif event == "minute":
                if r["day"] == day:
                    minutes.append(r)
                else:
                    issues["분봉 영업일 불일치"] += 1
            elif event == "release":
                if r["ok"]:
                    live.discard((g, r["tr"], r["key"]))
                else:
                    issues[f"해제 실패 {r['tr']} {r['code']}"] += 1
            elif event == "trade":
                if (config.get("check_p0") and r["symbol"] == SECONDARY and r["tr"] == KRX
                        and r["day"] == day):
                    pass  # Secondary ticks belong to the P0 replay, never to Samsung candles.
                elif r["day"] != day or r["symbol"] != "005930" or r["tr"] not in CHANNELS:
                    issues["체결 일자·종목·채널 불일치"] += 1
                elif all((g, tr, "005930") in live for tr in CHANNELS):
                    trades[g][r["tr"]].append(r)
            elif event == "timeout":
                issues[f"승인 대기 초과 {r['tr']} {r['key']}"] += 1
            elif event == "error":
                issues[r["stage"]+" "+str(r.get("reason", ""))] += 1
            elif event == "disconnect":
                if g in vi_start:
                    windows.append((vi_start.pop(g), clock))
                live = {item for item in live if item[0] != g}
            elif event == "market":
                sym = r["symbol"]
                if (g, M, sym) not in live:
                    issues["미승인 장운영정보"] += 1
                    continue
                code = r["market"]
                if code in PHASES:
                    samples[code, sym].append((g, t))
                else:
                    other[sym, code or "-", r["expected"] or "-"] += 1
            elif event == "vi":
                if g not in vi_start:
                    issues["영업일자 승인 밖의 VI"] += 1
                    continue
                shapes[r["state"]] += 1
                if r["day"] == day and re.fullmatch(r"[0-9A-Z]{6}", r["symbol"]):
                    raw_syms.add(r["symbol"])
                key = event_key(r, day)
                if not key:
                    issues["WS 날짜·코드·상태·시각 확인 필요"] += 1
                else:
                    duplicates += int(key in ws)
                    ws.add(key)
            elif event == "rest":
                polls += 1
                rows = r["rows"]
                full += int(len(rows) >= 30)
                if previous and (t-previous).total_seconds() > config["interval"]*2:
                    discontinuous += 1
                previous = t
                for row in rows:
                    key = event_key(row, day)
                    if not key:
                        issues["REST 형식·날짜 확인 필요 (중복 포함)"] += 1
                        continue
                    # A closed REST row also proves the activation time, but doesn't
                    # prove the WebSocket delivered a separate activation event.
                    rest.add(key[:3] + ("발동", key[1]))
                    rest.add(key)
            if event in ("java_start", "java_result"):
                java.append(r)
            if config.get("check_recovery") and event in ("switch", "channel_pause", "channel_result", "channel_abort"):
                trials.append(r)
            if config.get("check_p0"):
                p0.observe(r, live, day)
    if not config:
        return "수집 시작 기록 없음 · 판정 보류"
    for start in vi_start.values():
        windows.append((start, last.hour*3600 + last.minute*60 + last.second))
    a, b = symbols
    out = [f"KRX {day}  {config['at'][11:19]} ~ {last:%H:%M:%S} KST",
           "구독 승인 횟수 (재연결 포함)"]
    for tr, key in [(M, a), (M, b), (V, day)]:
        out.append(f"  {tr} {key}  {ack[tr,key]}회")
    out.append("\n장운영정보 MKOP_CLS_CODE · 두 종목의 첫 수신 시각")
    compared = 0
    for code, name in PHASES.items():
        x, y = samples[code, a], samples[code, b]
        def stamp(items):
            return items[0][1].strftime("%H:%M:%S.%f")[:-3] if items else "미관측"
        result = "비교 보류"
        if x and y and x[0][0] == y[0][0]:
            compared += 1
            diff = abs((x[0][1]-y[0][1]).total_seconds())
            result = f"차이 {diff:.3f}초"
        out.append(f"  {code} {name}  {a} {stamp(x)} / {b} {stamp(y)}  {result}")
    out.append(f"두 종목 같은 연결에서 공통 관측 {compared}/4종. 전 시장 공통성은 별도 검증.")
    if other:
        out.append("기타 (종목, 장코드, 예상코드) " + str(dict(other)))
    out.append("\n영업일자 VI · 실제 수신")
    outside = raw_syms - set(symbols)
    if not ack[V, day]:
        verdict = "날짜 키 승인 미확인"
    elif len(raw_syms) >= 2 and outside:
        verdict = "다종목 수신 확인 (전 종목 보장 미확인)"
    else:
        verdict = "다종목 범위 판정 보류"
    out.append(f"{verdict} · {len(raw_syms)}종목, 비교용 두 종목 외 {len(outside)}종목")
    out.append(f"상태별 원본 수 {dict(shapes)}, 중복 {duplicates}건")
    if outside:
        out.append("추가 종목 예시 " + ", ".join(sorted(outside)[:10]))
    opened = {k[:3] for k in ws if k[3] == "발동"}
    closed = {k[:3] for k in ws if k[3] == "해제"}
    for phase in ("발동", "해제"):
        recognized = {k[0] for k in ws if k[3] == phase}
        out.append(f"  {phase} 판독 {len(recognized)}종목 (비교 종목 외 {len(recognized-set(symbols))})")
    out.append(f"WS 발동 {len(opened)}건 / 해제 {len(closed)}건 / 양쪽 관측 {len(opened & closed)}쌍")
    out.append(f"REST 성공 {polls}회 / 30건 이상 {full}회 / 조회 간격 2배 초과 {discontinuous}회")
    out.append("REST 대조 · 영업일자 구독 승인~종료 구간 안의 이벤트만 비교")
    eligible = {k for k in rest if any(lo < second(k[4]) < hi for lo, hi in windows)}
    for phase in ("발동", "해제"):
        wanted = {k for k in eligible if k[3] == phase}
        missing = wanted - ws
        out.append(f"  {phase} REST 표본 {len(wanted)}건 / WS 일치 {len(wanted & ws)}건 / 미대조 {len(missing)}건")
        for k in sorted(missing)[:5]:
            out.append(f"    {k[0]} {k[4]} (발동 {k[1]}, 종류 {k[2]})")
    out.append(f"구간 밖 REST {len(rest-eligible)}건 / REST에서 못 찾은 WS {len(ws-rest)}건")
    out.append("비교 한계: REST 최근 30건 제한, 연결 단절 감지 지연, 시계 차이로 미대조 가능.")
    if full:
        out.append("30건 상한 도달. 두 조회 사이에 밀려난 데이터는 비교할 수 없음.")
    if not eligible:
        out.append("비교 가능한 REST 표본 없음. 누락 여부 판정 보류.")
    if config.get("compare_trades") or trades or modes:
        out.extend(comparison(trades, modes, ack))
    if config.get("check_overlap") or minutes:
        out.extend(overlap_report(trades, minutes, csv_path))
    if config.get("check_p0"):
        out.extend(p0.report(trades, minutes))
    if config.get("check_recovery"):
        out.extend(results(trials))
    if config.get("check_java"):
        out.extend(java_trial.summary(java))
    if bad:
        issues["손상된 로그 행"] += bad
    out.append("오류·확인 필요 " + (str(dict(issues)) if issues else "없음"))
    return "\n".join(out)+"\n"
