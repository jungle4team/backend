"""Offline P0 diagnostics. A simulated view is not a live WTS acceptance test."""
from collections import Counter, defaultdict
from time import perf_counter_ns

from overlap import MARKETS, candle, minute_windows
from trades import BOOKS, CHANNELS, KRX, NXT, UN, NAMES, PRIMARY, SECONDARY, fingerprint


def p99(values):
    if not values:
        return "미관측"
    return f"{sorted(values)[(99*len(values)-1)//100]/1e6:.3f}ms"


def ohlcv(bar):
    return tuple(bar[k] for k in ("open", "high", "low", "close", "volume"))


def ordered(rows):
    return sorted(rows, key=lambda r: (r["clock"], r["cumulative"]))


def gaps(rows):
    return sum(b["cumulative"] != a["cumulative"] + b["qty"]
               for a, b in zip(rows, rows[1:]))


def minute_report(groups, samples):
    # Each market has its own cumulative sequence. Only use minutes bracketed
    # on BOTH sides in the same generation, never borrow a reconnect boundary.
    closed = {}
    for r in samples:
        for m, bar in r["bars"].items():
            if m < r["clock"][:4]:
                closed[MARKETS[r["market"]], m] = bar
    windows = minute_windows({g: {tr: ordered(rows) for tr, rows in group.items()}
                              for g, group in groups.items()})
    counts, complete, errors = defaultdict(Counter), defaultdict(dict), []
    intact = defaultdict(dict)
    for (tr, m), candidates in sorted(windows.items()):
        if len(candidates) != 1:
            counts[tr]["경계 중복"] += 1
            continue
        gen, prev, rows, after = candidates[0]
        if gaps([prev, *rows, after]):
            counts[tr]["누적량 불연속"] += 1
            errors.append(f"{NAMES[tr]} {m} 누적량")
            continue
        intact[gen, m][tr] = rows
        final = closed.get((tr, m))
        if not final:
            counts[tr]["REST 없음"] += 1
        elif ohlcv(candle(rows)) != ohlcv(final):
            counts[tr]["불일치"] += 1
            errors.append(f"{NAMES[tr]} {m} OHLCV")
        else:
            counts[tr]["일치"] += 1
            complete[gen, m][tr] = rows
    out = ["2안 · 시장별 독립 체결과 마감 후 REST 대조 (경계 분 제외)"]
    for tr in CHANNELS:
        out.append(f"  {NAMES[tr]} {dict(counts[tr]) or '표본 부족'}")
    common = [group for group in complete.values() if len(group) == 3]
    out.append(f"  세 시장 동시 일치 {len(common)}분 / 이상 {', '.join(errors[:12]) or '미관측'}")
    # A split is tested only from the unified feed. Never label a trade by
    # matching it to the individual reference or by its market session code.
    missing = surplus = mixed = single = unknown = wrong = bar_errors = 0
    for group in common:
        individual = group[KRX] + group[NXT]
        expected = Counter(map(fingerprint, individual))
        actual = Counter(map(fingerprint, group[UN]))
        missing += sum((expected-actual).values())
        surplus += sum((actual-expected).values())
        seconds = defaultdict(set)
        for tick in individual:
            seconds[tick["clock"]].add(tick["tr"])
        mixed += sum(len(v) == 2 for v in seconds.values())
        single += sum(len(v) == 1 for v in seconds.values())
        split = {KRX: [], NXT: []}
        for tick in group[UN]:
            # Literal, single-field suffixes are exploratory only.
            label = tuple(tick.get("extra", ()))
            tr = {("KRX",): KRX, ("J",): KRX, ("NXT",): NXT, ("NX",): NXT}.get(label)
            if tr:
                split[tr].append(tick)
            else:
                unknown += 1
        for tr, part in split.items():
            ref = Counter(map(fingerprint, group[tr]))
            observed = Counter(map(fingerprint, part))
            wrong += sum((ref-observed).values()) + sum((observed-ref).values())
            if not part or ohlcv(candle(part)) != ohlcv(candle(group[tr])):
                bar_errors += 1
    out.append("1안 · 통합 단독 분리 판정 보류 (확인된 체결 거래소 필드 없음)")
    if common:
        out.append(f"  동일 초 양 시장 체결 {mixed}초 / 한 시장만 체결 {single}초 / "
                   f"통합 누락 후보 {missing}건 / 초과 후보 {surplus}건")
        if unknown:
            out.append(f"  추가 코드로 구분 불가 {unknown}건 · 미확인 코드는 추정하지 않음")
        else:
            out.append(f"  미확인 추가 코드 가설 · 거래소별 차집합 {wrong}건 / OHLCV 불일치 {bar_errors}봉")
    else:
        out.append("  세 시장 공통 완전 분 없음 · 판정 보류")
    # Simulate a disconnect spanning a minute boundary. Withhold the tail of
    # the first bar and ALL ticks in the next one. Only later REST snapshots
    # may supply replacements. Reference ticks never enter the repair path.
    repairs = Counter()
    for (gen, m), group in intact.items():
        next_minute = f"{int(m)+1:04d}"  # the trial is entirely within 10:00–10:10
        following = intact.get((gen, next_minute), {})
        for tr in group.keys() & following.keys():
            source = group[tr]
            partial = {m: candle(source[:-1])} if len(source) > 1 else {}
            expected = {m: ohlcv(candle(source)), next_minute: ohlcv(candle(following[tr]))}
            for sample in samples:
                if MARKETS[sample["market"]] != tr or sample["clock"][:4] <= next_minute:
                    continue
                if all(k in sample["bars"] for k in expected):
                    partial.update({k: sample["bars"][k] for k in expected})
                    if all(ohlcv(partial[k]) == expected[k] for k in expected):
                        repairs["일치"] += 1
                        break
            else:
                repairs["미복구"] += 1
    out.append(f"단절 모의 · 직전 봉 꼬리와 다음 분 전체 제거 후 REST 교체 {dict(repairs) or '연속 표본 부족'}")
    return out


class View:
    """Two simulated tabs. Data survives a change of view, request tokens do not."""
    def __init__(self):
        self.tabs = {}
        self.responses = {}
        self.refs = Counter()
        self.bars = {}
        self.current = {}
        self.version = 0

    def select(self, tab, key):
        if tab in self.tabs:
            self.refs[self.tabs[tab][0]] -= 1
        self.version += 1
        self.responses.pop(tab, None)
        self.tabs[tab] = key, self.version
        self.refs[key] += 1
        return self.tabs[tab]

    def accept(self, tab, token):
        return self.tabs.get(tab) == token

    def deliver(self, tab, token, payload):
        # A late REST result must not overwrite a newer view, even after A→B→A.
        if self.accept(tab, token):
            self.responses[tab] = payload

    def update(self, r):
        key = r["symbol"], r["tr"]
        m = r["clock"][:4]
        px, qty = r["price"], r["qty"]
        rank = r["clock"], r["cumulative"]
        bar = self.bars.get((key, m))
        if not bar:
            bar = [px, px, px, px, 0, rank, rank]
            self.bars[key, m] = bar
        if rank < bar[5]:
            bar[0], bar[5] = px, rank
        if rank >= bar[6]:
            bar[3], bar[6] = px, rank
        bar[1], bar[2] = max(bar[1], px), min(bar[2], px)
        bar[4] += qty
        self.current[key] = max(m, self.current.get(key, ""))

    def snapshot(self, tab):
        key = self.tabs[tab][0]
        m = self.current.get(key)
        return (key, m, tuple(self.bars[key, m][:5])) if m else None


def replay(batches):
    """Compare the switching view to independent, non-switching batch aggregates."""
    stats = Counter()
    processing, switching = [], []
    for rows in batches:
        view = View()
        a, b = (PRIMARY, KRX), (SECONDARY, KRX)
        token = view.select(1, a)
        view.select(2, a)
        if view.refs[a] != 2 or len(view.refs) != 1:
            stats["오류"] += 1
        view.select(2, b)
        reference = defaultdict(list)
        minute = None
        idx = due = 0
        # Replay in arrival order, including same-second inversions.
        for r in rows:
            key = r["symbol"], r["tr"]
            start = perf_counter_ns()
            view.update(r)
            processing.append(perf_counter_ns()-start)
            reference[key, r["clock"][:4]].append(r)
            if not all((PRIMARY, tr) in view.current for tr in CHANNELS):
                continue
            boundary = r["clock"][:4] != minute
            if not boundary and r["received_ns"] < due:
                continue
            # Check the first frame at every minute boundary and every 5s.
            minute = r["clock"][:4]
            due = r["received_ns"] + 5_000_000_000
            idx += 1
            selected = PRIMARY, CHANNELS[idx % 3]
            start = perf_counter_ns()
            old = token
            token = view.select(1, selected)
            visible = view.snapshot(1)
            switching.append(perf_counter_ns()-start)
            stats["전환"] += 1
            view.deliver(1, token, visible)
            view.deliver(1, old, ("stale", old))
            if view.responses.get(1) != visible:
                stats["오류"] += 1
            for target, actual in ((selected, visible), (b, view.snapshot(2))):
                if target not in view.current:
                    continue
                m = max(m for k, m in reference if k == target)
                expected = ohlcv(candle(ordered(reference[target, m])))
                if actual != (target, m, expected):
                    stats["오류"] += 1
                if target == b:
                    stats["B 대조"] += 1
            if view.refs[b] != 1:
                stats["오류"] += 1
        for (k, m), ticks in reference.items():
            if tuple(view.bars[k, m][:5]) != ohlcv(candle(ordered(ticks))):
                stats["오류"] += 1
    if not stats["전환"]:
        return ["모의 전환 표본 없음 · 판정 보류"]
    return [f"두 탭 모의 재생 · 전환 {stats['전환']}회 / 전환 시 B 대조 {stats['B 대조']}회 / "
            f"화면·분봉·요청 버전 오류 {stats['오류']}건",
            f"  로컬 모형 p99 · 틱 처리 {p99(processing)} / 전환→캐시 조회 {p99(switching)}"]


class Observation:
    def __init__(self):
        self.batches = defaultdict(list)
        self.switch_batches = defaultdict(list)
        self.requests = {}
        self.latencies = defaultdict(list)
        self.attempts = Counter()
        self.late = self.invalid = 0
        self.handling = []

    def observe(self, r, live, day):
        event = r["event"]
        if event not in ("switch", "book", "trade", "release"):
            return
        g, tr = r["gen"], r["tr"]
        if "decode_ns" in r:
            self.handling.append(r["decode_ns"])
        if event == "switch":
            self.attempts[tr] += 1
            self.requests[g, tr] = r["requested_ns"]
        elif event == "release":
            self.requests.pop((g, tr), None)
        elif (g, tr, r["symbol"]) not in live:
            self.late += 1
        elif event == "book":
            if not r["bid"] or r["bid"] >= r["ask"]:
                self.invalid += 1
                return
            start = self.requests.pop((g, tr), None)
            if start is not None:
                self.latencies[tr].append(r["received_ns"]-start)
        elif r["day"] == day and tr in CHANNELS and r["symbol"] in (PRIMARY, SECONDARY):
            self.batches[g].append(r)
            # The three-slot schedule releases two markets before B joins.
            # Do not replay switches against the obsolete, still cached A prices.
            if all((g, tr_id, PRIMARY) in live for tr_id in CHANNELS):
                self.switch_batches[g].append(r)

    def report(self, groups, minutes):
        out = ["\nP0 · 다중 종목과 시장 전환 (실측과 모의 재생 구분)"]
        for g, rows in self.batches.items():
            series = defaultdict(list)
            for r in rows:
                series[r["symbol"], r["tr"]].append(r)
            def common(keys):
                if not all(series.get(k) for k in keys):
                    return "미관측"
                lo = max(series[k][0]["received_ns"] for k in keys)
                hi = min(series[k][-1]["received_ns"] for k in keys)
                if hi <= lo:
                    return "공통 시간 없음"
                parts = [[r for r in series[k] if lo <= r["received_ns"] <= hi] for k in keys]
                if not all(parts):
                    return "공통 표본 부족"
                return (f"{(hi-lo)/1e9:.2f}초 / 건수 {[len(p) for p in parts]} / "
                        f"누적량 불연속 {[gaps(ordered(p)) for p in parts]}")
            pair = [(PRIMARY, KRX), (SECONDARY, KRX)]
            out.append(f"  연결 {g} · 삼성전자·SK하이닉스 KRX {common(pair)}")
            out.append(f"  A KRX·NXT·통합 + B KRX {common([(PRIMARY, t) for t in CHANNELS]+pair[1:])}")
        if not self.batches:
            out.append("  승인 후 체결 없음 · 판정 보류")
        for tr, market in BOOKS.items():
            values = self.latencies[tr]
            out.append(f"  {NAMES[market]} 호가 요청→첫 유효 1호가 {len(values)}/{self.attempts[tr]}회 · p99 {p99(values)}")
        out.append(f"  미승인·해제 후 프레임 {self.late}건 / 무효 호가 {self.invalid}건")
        out.append(f"  실측 · 소켓 수신 반환→행 파싱 p99 {p99(self.handling)} (화면 지연 제외)")
        out.extend(minute_report(groups, minutes))
        out.extend(replay(self.switch_batches.values()))
        out.append("실제 WTS 탭 공유·화면 렌더링·복구는 미검증. 분할 수집과 모의 재생만으로 P0 통과 판정 금지.")
        return out
