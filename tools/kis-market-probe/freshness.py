"""Offline KRX freshness experiment. All intervals are half-open, in monotonic ms."""
from bisect import bisect_left, bisect_right
from collections import Counter, defaultdict
import csv
from math import ceil
from pathlib import Path
import time

from trades import KRX

QUIET = (500, 1000, 2000, 3000, 5000, 10000)
CHANNEL = (1000, 2000, 3000, 5000, 10000, 30000)
POLICIES = [(q, c) for q in QUIET for c in CHANNEL if q <= c]
DURATIONS = (500, 1000, 2000, 3000, 5000, 10000, 30000, 45000)
MODES = ("trade", "book", "both")
TRACE = "freshness-ms.csv"


class Recorder:
    """Already sanitized quotes only. Never write raw frames or ACK bodies."""
    def __init__(self, path):
        self.file = path.open("x", newline="", encoding="utf-8", buffering=65536)
        self.writer = csv.writer(self.file)
        self.writer.writerow(("kst", "received_ms", "gen", "symbol", "kind", "exchange_time", "qty", "volume"))
        self.origin = time.monotonic_ns()
        self.failed = False

    def emit(self, *values):
        if self.failed:
            return
        try:
            self.writer.writerow(values)
        except OSError:
            self.failed = True
            print("시세 지연 실험 기록 중단. 기존 검증은 계속합니다.", flush=True)

    def boundary(self, event, data):
        if event in ("disconnect", "timeout", "demo_timeout", "java_timeout"):
            self.emit("", "", data["gen"], "*", "reset", "", "", "")
        elif event in ("ack", "release", "demo_ack", "demo_release", "java_ack", "java_release") \
                and data.get("ok") and data["tr"] in (KRX, "H0STASP0"):
            self.emit("", "", data["gen"], data["key"], "reset", "", "", "")

    def quote(self, at, ns, gen, kind, f):
        if kind == "trade":
            regular = (f[34], f[35], f[43], f[46]) == ("20", "N", "0", "2")
        else:
            regular = (f[2], f[62]) == ("0", "2") and int(f[3]) > int(f[13]) > 0 \
                and int(f[23]) > 0 and int(f[33]) > 0
        self.emit(at.isoformat(timespec="milliseconds"), (ns-self.origin)//1_000_000, gen, f[0],
                  kind if regular else "reset", f[1], f[12] if kind == "trade" else "",
                  f[13] if kind == "trade" else "")

    def close(self):
        try:
            self.file.close()
        except OSError:
            self.failed = True


def segments(path, counters):
    # Do not bridge a reconnect, subscription change, trading halt or observed volume gap.
    active = {}
    with path.open(encoding="utf-8", newline="") as source:
        rows = csv.reader(source)
        next(rows, None)
        for row in rows:
            try:
                at, ms, gen, symbol, kind, clock, qty, volume = row
                if symbol == "*":
                    active.clear()
                    continue
                if kind == "reset" or not "09:00" <= at[11:16] < "15:20":
                    active.pop(symbol, None)
                    continue
                if kind not in ("trade", "book") or len(symbol) != 6 or not symbol.isdigit():
                    raise ValueError
                ms = int(ms)
                if kind == "trade":
                    volume, qty = int(volume), int(qty)
            except ValueError:
                counters["invalid"] += 1
                active.clear()
                continue
            period = "open" if at[11:16] < "09:15" else "close" if at[11:16] >= "15:00" else "regular"
            key = (symbol, period)
            identity = (gen, at[:10], period)
            state = active.get(symbol)
            if state and (state["id"] != identity or ms < state["last"]):
                state = None
            if state and clock < state.get(kind, ""):
                counters["reversed"] += 1
                continue
            if state and kind == "trade" and "volume" in state:
                if volume <= state["volume"]:
                    counters["duplicate"] += 1
                    continue
                if volume - state["volume"] != qty:
                    counters["gap"] += 1
                    state = None
            if state is None:
                state = active[symbol] = dict(id=identity, trade_ms=[], book_ms=[])
                yield key, state["trade_ms"], state["book_ms"]
            state[kind] = clock
            state["last"] = ms
            if kind == "trade":
                state["volume"] = volume
            stamps = state[kind+"_ms"]
            if not stamps or stamps[-1] != ms:
                stamps.append(ms)


class Spans:
    """Index disjoint time intervals for exact first-detection queries."""
    def __init__(self):
        self.starts, self.ends = [], []
        self.total = 0

    def add(self, lo, hi):
        if lo >= hi:
            return
        self.total += hi-lo
        if self.ends and self.ends[-1] == lo:
            self.ends[-1] = hi
        else:
            self.starts.append(lo)
            self.ends.append(hi)

    def next(self, ms, end):
        i = bisect_right(self.ends, ms)
        return min(end, max(ms, self.starts[i])) if i < len(self.ends) else end


def timeline(trades, books):
    """Merge both channels once. Simultaneous events have the same receipt time."""
    i = j = 0
    trade = book = None
    while i < len(trades) or j < len(books):
        if j == len(books) or (i < len(trades) and trades[i] <= books[j]):
            trade = trades[i]
            i += 1
        else:
            book = books[j]
            j += 1
        if trade is not None and book is not None:
            yield trade, book


def indexes(updates, quiet, channel):
    normal, book_quiet, trade_quiet = Spans(), Spans(), Spans()
    for (trade, book), (nt, nb) in zip(updates, updates[1:]):
        lo = max(trade, book)
        hi = min(max(nt, nb), lo+quiet, min(trade, book)+channel)
        normal.add(lo, hi)
        # During a single-channel loss, the other channel may still renew the joint timeout.
        book_quiet.add(max(lo, book+quiet), hi)
        trade_quiet.add(max(lo, trade+quiet), hi)
    return normal, book_quiet, trade_quiet


def detect(mode, trade, book, quiet, channel, spans, end):
    """First injected expiry while the unmodified control would still be usable."""
    normal, book_quiet, trade_quiet = spans
    if mode == "both":
        return normal.next(min(max(trade, book)+quiet, min(trade, book)+channel), end)
    frozen, other_quiet = (trade, book_quiet) if mode == "trade" else (book, trade_quiet)
    return min(normal.next(frozen+channel, end), other_quiet.next(frozen+quiet, end))


def trials(trades, books, start, end):
    # Vary the phase against whole-second exchange/batch clocks, identically for every policy.
    for t in range(start+1, end, 5003):
        i, j = bisect_left(trades, t), bisect_left(books, t)
        if i == len(trades) or j == len(books):
            break
        for mode, first in zip(MODES, (trades[i], books[j], min(trades[i], books[j]))):
            lengths = [d for d in DURATIONS if first < t+d <= end]
            if lengths:
                yield t, trades[i-1], books[j-1], mode, lengths


def evaluate(groups, policies=POLICIES):
    totals = defaultdict(Counter)
    counts = defaultdict(Counter)
    delays = defaultdict(list)
    for key, trades, books in groups:
        if not trades or not books:
            continue
        start, end = max(trades[0], books[0]), min(trades[-1], books[-1])
        if start >= end:
            continue
        updates = list(timeline(trades, books))
        # Both channels must be observed beyond every scored interval.
        while updates and max(updates[-1]) >= end:
            updates.pop()
        updates.append((end, end))
        windows = list(trials(trades, books, start, end))
        for q, c in policies:
            policy = (*key, q, c)
            spans = indexes(updates, q, c)
            normal = spans[0]
            total = totals[policy]
            total["observed"] += end-start
            total["blocked"] += end-start-normal.total
            total["trade_ms_count"] += bisect_left(trades, end)-bisect_left(trades, start)
            for t, trade, book, mode, lengths in windows:
                already = t >= min(max(trade, book)+q, min(trade, book)+c)
                if not already:
                    delay = detect(mode, trade, book, q, c, spans, end)-t
                for d in lengths:
                    case = (*policy, mode, d)
                    if already:
                        counts[case]["excluded"] += 1
                    else:
                        counts[case]["n"] += 1
                        if delay < d:
                            delays[case].append(delay)
    for policy, total in sorted(totals.items()):
        observed, blocked = total["observed"], total["blocked"]
        for mode in MODES:
            for duration in DURATIONS:
                case = (*policy, mode, duration)
                n = counts[case]["n"]
                hits = sorted(delays[case])
                missed = n-len(hits)
                yield dict(zip(("symbol", "period", "quiet_ms", "channel_ms", "drop", "duration_ms"), case),
                           observed_ms=observed, blocked_ms=blocked, fp_proxy_pct=round(100*blocked/observed, 5),
                           trade_updates_per_min=round(60000*total["trade_ms_count"]/observed, 2),
                           excluded_preblocked=counts[case]["excluded"], trials=n, detected=len(hits), missed=missed,
                           fn_pct=round(100*missed/n, 5) if n else "",
                           mean_ms=round(sum(hits)/len(hits), 2) if hits else "",
                           p50_ms=hits[ceil(.5*len(hits))-1] if hits else "",
                           p95_ms=hits[ceil(.95*len(hits))-1] if hits else "")


def summarize(folder):
    path = folder / TRACE
    counters = Counter()
    groups = list(segments(path, counters)) if path.exists() else []
    rows = list(evaluate(groups))
    out = ["\nKRX 시세 지연 · 녹화본 장애 주입 (밀리초)",
           "정상 추정 시간 중 차단 비율은 오탐률 추정치. 주입 중 원본과 달리 차단된 첫 시점을 감지로 집계.",
           f"누적량 단절 {counters['gap']}회, 손상 행 {counters['invalid']}개. 재구독·장 상태 변경 경계 분리."]
    if not rows:
        out.append("체결·호가 동시 관측 구간 없음 · 판정 보류")
    else:
        out.append(f"유효 기준 {len(POLICIES)}조합 × 체결/호가/양쪽 × {len(DURATIONS)}개 길이 · 상세 freshness.csv")
        out.append("10초 장애 비교 · 기준은 전체/채널(ms), 결과는 미탐률(시도 수)/감지 p95(ms), —는 표본 없음")
        for r in rows:
            policy = r["quiet_ms"], r["channel_ms"]
            if policy not in ((500,1000), (1000,2000), (2000,5000), (3000,5000), (5000,10000), (10000,30000)) or r["duration_ms"] != 10000:
                continue
            if policy == (500, 1000) and r["drop"] == "trade":
                out.append(f"{r['symbol']} {r['period']} 관측 {r['observed_ms']}ms · 체결 갱신 {r['trade_updates_per_min']}/분")
            if r["drop"] == "trade":
                out.append(f"  {policy[0]}/{policy[1]} 오탐 추정 {r['fp_proxy_pct']}%")
            delay = r['p95_ms'] if r['detected'] else "미감지"
            result = f"{r['fn_pct']}%({r['trials']})/{delay}" if r["trials"] else "—"
            out[-1] += f"  {r['drop']} {result}"
        if not any(r["trials"] for r in rows):
            out.append("유효 장애 주입 표본 없음 · 미탐률과 감지 지연 판정 보류")
        if len({r["symbol"] for r in rows}) < 2:
            out.append("단일 종목만 관측 · 유동성 간 비교 보류")
    with (folder / "freshness.csv").open("w", encoding="utf-8", newline="") as f:
        if rows:
            writer = csv.DictWriter(f, fieldnames=list(rows[0]))
            writer.writeheader()
            writer.writerows(rows)
    return "\n".join(out)+"\n"


if __name__ == "__main__":
    import sys
    print(summarize(Path(sys.argv[1])))
