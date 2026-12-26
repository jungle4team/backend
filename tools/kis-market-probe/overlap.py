"""Compare live Samsung minute snapshots with the three independently recorded streams."""
import asyncio
from collections import Counter, defaultdict
import csv
from datetime import timedelta
import re
import time

from trades import KRX, NXT, UN, NAMES

MARKETS = {"J": KRX, "NX": NXT, "UN": UN}
TR_ID = "FHKST03010200"
ENDPOINT = "/uapi/domestic-stock/v1/quotations/inquire-time-itemchartprice"


def number(row, field):
    s = str(row.get(field, "")).strip()
    if not re.fullmatch(r"[0-9]{1,20}", s):
        raise ValueError(field)
    return int(s)


def snapshot(payload, day):
    if payload.get("rt_cd") != "0":
        raise ValueError("rejected")
    head = payload["output1"]
    bars = {}
    for row in payload["output2"]:
        if row["stck_bsop_date"] != day:
            continue
        stamp = row["stck_cntg_hour"]
        if not re.fullmatch(r"(?:[01][0-9]|2[0-3])[0-5][0-9]00", stamp) or stamp[:4] in bars:
            raise ValueError("ambiguous minute")
        bars[stamp[:4]] = dict(open=number(row, "stck_oprc"), high=number(row, "stck_hgpr"),
                               low=number(row, "stck_lwpr"), close=number(row, "stck_prpr"),
                               volume=number(row, "cntg_vol"), turnover=number(row, "acml_tr_pbmn"))
    if not bars:
        raise ValueError("no same-day bars")
    return dict(bars=bars, cumulative=number(head, "acml_vol"),
                turnover=number(head, "acml_tr_pbmn"), price=number(head, "stck_prpr"))


def fetch_minute(base, headers, market, now):
    import requests
    start = now()
    day, clock = start.strftime("%Y%m%d"), start.strftime("%H%M%S")
    params = dict(FID_COND_MRKT_DIV_CODE=market, FID_INPUT_ISCD="005930",
                  FID_INPUT_HOUR_1=clock, FID_PW_DATA_INCU_YN="N", FID_ETC_CLS_CODE="")
    begin = time.monotonic_ns()
    response = requests.get(base + ENDPOINT, headers=dict(headers, tr_id=TR_ID),
                            params=params, timeout=5, allow_redirects=False)
    end = time.monotonic_ns()
    finish = now().strftime("%H%M%S")
    response.raise_for_status()
    return dict(day=day, market=market, clock=clock, finish=finish, begin_ns=begin, end_ns=end,
                **snapshot(response.json(), day))


async def poll_minutes(base, headers, window, now, log):
    # Leave the partial subscription minute out. Allow a final pull after the WS trial.
    start, stop = window
    due = start + timedelta(minutes=1, seconds=3)
    limit = stop + timedelta(seconds=30)
    markets = tuple(MARKETS)
    i = 0
    while now() < limit:
        if now() < due:
            await asyncio.sleep(min(30, max(0, (due-now()).total_seconds())))
            continue
        market = markets[i % len(markets)]
        i += 1
        try:
            data = await asyncio.to_thread(fetch_minute, base, headers, market, now)
            log("minute", **data)
        except Exception as exc:
            log("error", stage="분봉 "+market, reason=type(exc).__name__)
        # No burst or catch-up after sleep, network delays or rate limiting.
        due = now() + timedelta(seconds=3)


def candle(ticks):
    prices = [t["price"] for t in ticks]
    return dict(open=prices[0], high=max(prices), low=min(prices), close=prices[-1],
                volume=sum(t["qty"] for t in ticks), turnover=ticks[-1].get("turnover"))


def minute_windows(groups):
    """Require ticks on both sides within the same connection. Do not stitch sessions."""
    windows = defaultdict(list)
    for gen, group in groups.items():
        for tr, stream in group.items():
            by_min = defaultdict(list)
            for i, tick in enumerate(stream):
                by_min[tick["clock"][:4]].append(i)
            for minute, idx in by_min.items():
                first, last = idx[0], idx[-1]
                if not first or last+1 >= len(stream):
                    continue
                before, after = stream[first-1], stream[last+1]
                if not before["clock"][:4] < minute < after["clock"][:4]:
                    continue
                if last-first+1 != len(idx):
                    continue
                windows[tr, minute].append((gen, before, stream[first:last+1], after))
    return windows


def evaluate(sample, windows, closed):
    market = sample["market"]
    minute = sample["clock"][:4]
    key = (MARKETS[market], minute)
    result = dict(market=market, clock=sample["clock"],
                  rtt_ms=round((sample["end_ns"]-sample["begin_ns"])/1e6, 2),
                  rest_cumulative=sample["cumulative"])
    def stop(reason):
        return dict(result, status=reason)
    if sample["finish"][:4] != minute:
        return stop("조회 중 분 전환")
    bar = sample["bars"].get(minute)
    if not bar or not bar["volume"]:
        return stop("현재 분봉 없음")
    result["rest_volume"] = bar["volume"]
    candidates = windows.get(key, [])
    if len(candidates) != 1:
        return stop("같은 연결의 온전한 분 없음")
    gen, before, ticks, after = candidates[0]
    result["gen"] = gen
    begin, end = sample["begin_ns"], sample["end_ns"]
    if not before["received_ns"] <= begin <= end <= after["received_ns"]:
        return stop("수신 구간 밖")
    if any(b["cumulative"] != a["cumulative"] + b["qty"] or b["clock"] < a["clock"]
           for a, b in zip([before]+ticks, ticks+[after])):
        return stop("누적량 불연속 또는 역순")
    buffered = [t for t in ticks if begin <= t["received_ns"] <= end]
    result.update(buffer_ticks=len(buffered), buffer_qty=sum(t["qty"] for t in buffered))
    # Independently test the summary and the bar. Never infer a shared cut just from HTTP time.
    # This is an offline reference. A client subscribing mid-minute may lack 'before'.
    boundary = before["cumulative"] + bar["volume"]
    summary_matches = (boundary == sample["cumulative"] and sample["turnover"] == bar["turnover"]
                       and sample["price"] == bar["close"])
    result.update(bar_implied_cumulative=boundary, summary_matches=summary_matches)
    cut = next((i+1 for i, t in enumerate(ticks) if t["cumulative"] == boundary), None)
    if not cut:
        return stop("대응하는 누적량 없음")
    last_tick = ticks[cut-1]
    if not bar["turnover"] or candle(ticks[:cut]) != bar:
        return stop("분봉 OHLCV·누적대금 불일치")
    result.update(cut_clock=last_tick["clock"], cut_index=cut, cut_turnover=bar["turnover"],
                  cut_ms_from_request=round((last_tick["received_ns"]-begin)/1e6, 2))
    # Simulate a click at request start. Only ticks received since then are available.
    received = [t for t in ticks if t["received_ns"] >= begin]
    rest_ahead = [t for t in buffered if t["cumulative"] <= boundary]
    tail = [t for t in received if t["cumulative"] > boundary]
    result.update(overlap_ticks=len(rest_ahead), overlap_qty=sum(t["qty"] for t in rest_ahead),
                  late_overlap_qty=sum(t["qty"] for t in received
                                       if t["received_ns"] > end and t["cumulative"] <= boundary),
                  naive_volume=bar["volume"]+sum(t["qty"] for t in received),
                  joined_volume=bar["volume"]+sum(t["qty"] for t in tail))
    final = closed.get(key)
    if not final:
        return stop("마감 후 REST 미확인")
    result.update(final_volume=final["volume"],
                  naive_error=result["naive_volume"]-final["volume"],
                  joined_error=result["joined_volume"]-final["volume"])
    if candle(ticks) != final:
        return stop("마감 분봉과 전체 틱 불일치")
    if not summary_matches:
        return stop("REST 요약과 분봉 기준 불일치")
    following = tail[0] if tail else after
    if following["cumulative"] != boundary + following["qty"]:
        return stop("요청 전 미반영 틱 존재")
    # Prefix equality above plus the contiguous suffix proves OHLCV equality for this sample.
    if result["joined_error"]:
        return stop("연결 후 거래량 불일치")
    return stop("표본 일치")


def analyze(groups, samples):
    windows = minute_windows(groups)
    closed = {}
    for s in samples:
        # Sorted by local receipt, one HTTP request at a time. Use the latest later observation.
        for minute, bar in s["bars"].items():
            if minute < s["clock"][:4]:
                closed[MARKETS[s["market"]], minute] = bar
    return [evaluate(s, windows, closed) for s in samples if "1001" <= s["clock"][:4] < "1010"]


def overlap_report(groups, samples, csv_path=None):
    rows = analyze(groups, samples)
    out = ["\n삼성전자 REST 분봉과 실시간 체결 · 10:01~10:09 KST",
           "중복량은 각 조회를 독립적인 상세 진입으로 가정해 측정한다. 표본 간 합산 금지."]
    if csv_path is not None and rows:
        columns = list(dict.fromkeys(k for row in rows for k in row))
        with csv_path.open("x", encoding="utf-8-sig", newline="") as file:
            writer = csv.DictWriter(file, fieldnames=columns)
            writer.writeheader()
            writer.writerows(rows)
    for market, tr in MARKETS.items():
        group = [r for r in rows if r["market"] == market]
        matched = [r for r in group if r["status"] == "표본 일치"]
        counts = Counter(r["status"] for r in group)
        out.append(f"  {NAMES[tr]} 조회 {len(group)}회 / 마감까지 일치 {len(matched)}회 / "
                   f"보류 {len(group)-len(matched)}회")
        prefixes = [r for r in group if "cut_index" in r]
        out.append(f"    분봉과 틱 경계 후보 {len(prefixes)}회 / 그중 REST 요약과 불일치 "
                   f"{sum(not r['summary_matches'] for r in prefixes)}회")
        if counts:
            out.append("    " + " · ".join(f"{k} {v}" for k, v in counts.items()))
        if not matched:
            out.append("    유효 표본 없음 · 경계 판정 보류")
            continue
        active = [r for r in matched if r["buffer_ticks"]]
        overlaps = [r for r in active if r["overlap_ticks"]]
        late = [r for r in matched if r["late_overlap_qty"]]
        out.append(f"    요청 중 틱 수신 {len(active)}회 / 그중 중복 {len(overlaps)}회 / "
                   f"응답 후 늦은 중복 {len(late)}회")
        if not overlaps and not late:
            out.append("    중복 미관측 · 중복이 발생하지 않는다는 근거로 사용할 수 없음")
        example = max(matched, key=lambda r: r["naive_error"])
        out.append(f"    최대 단순 합산 오차 사례 {example['clock']} · "
                   f"경계 후보 {example['cut_clock']} 당일 누적 {example['rest_cumulative']}주 · "
                   f"버퍼 {example['buffer_qty']}주 중 중복 {example['overlap_qty']}주 · "
                   f"늦은 중복 {example['late_overlap_qty']}주 · "
                   f"단순 {example['naive_error']:+}주 / 중복 제외 {example['joined_error']:+}주")
    out.append("공통 체결 ID가 없어 경계는 관측된 후보다. 일치해도 이후 응답의 동시성은 보장되지 않는다.")
    return out
