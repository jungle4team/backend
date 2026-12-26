"""Single-socket market-data trials. A trial never spans two WS connections."""
import asyncio
from collections import Counter, defaultdict
from datetime import timedelta
import time

from overlap import number
from continuity import ordered, gaps as gap_count
from trades import BOOKS, CHANNELS, KRX, NAMES, PRIMARY, SECONDARY

KRX_BOOK = next(tr for tr, trade in BOOKS.items() if trade == KRX)


def checkpoint(base, headers, day, market='J'):
    """Use the same per-venue cumulative-volume fence as KisSnapshots.tradeVolume."""
    import requests
    response = requests.get(base + "/uapi/domestic-stock/v1/quotations/inquire-price",
                            headers=dict(headers, tr_id="FHKST01010100"),
                            params=dict(FID_COND_MRKT_DIV_CODE=market, FID_INPUT_ISCD=PRIMARY),
                            timeout=5, allow_redirects=False)
    response.raise_for_status()
    data = response.json()
    row = data.get("output") or {}
    if (data.get("rt_cd") != "0" or row.get("stck_shrn_iscd") != PRIMARY
            or row.get("stck_bsop_date", day) != day or row.get("temp_stop_yn") != "N"
            or not number(row, "stck_prpr")):
        raise ValueError("invalid checkpoint")
    return number(row, "acml_vol")


def fresh(row, now):
    if row["symbol"] != PRIMARY or not row["regular"]:
        return False
    stamp = row["clock"]
    at = now.replace(hour=int(stamp[:2]), minute=int(stamp[2:4]), second=int(stamp[4:]), microsecond=0)
    if not 0 <= (now-at).total_seconds() < 10:
        return False
    if row["tr"] in BOOKS:
        return 0 < row["bid"] < row["ask"] and min(row["ask_qty"], row["bid_qty"]) > 0
    return row["day"] == now.strftime("%Y%m%d") and 0 < row["qty"] <= row["cumulative"]


def join(volume, buffered, live):
    """Buffered ticks can advance the fence, but only a later live tick proves recovery."""
    skipped = 0
    for is_live, rows in ((False, buffered), (True, live)):
        for row in rows:
            if row["cumulative"] <= volume:
                skipped += 1
                continue
            if row["cumulative"] != volume + row["qty"]:
                return "volume-gap", skipped
            volume = row["cumulative"]
            if is_live:
                return "ok", skipped
    return "no-live-tick", skipped


class Uncertain(Exception):
    """A missing ACK makes the remaining subscription set unknowable."""


class Trial:
    def __init__(self, gen, log, now, change, listen, snapshot, full):
        self.gen, self.log, self.now = gen, log, now
        self.change, self.listen, self.snapshot = change, listen, snapshot
        self.full, self.active = full, None
        self.demo_only = False
        self.isolated = False
        self.rows = defaultdict(list)
        self.last_tick = {}
        self.approved_at = {}
        self.uncertain = self.limited = False
        self.opened = set(CHANNELS if full else [KRX])

    @property
    def demo(self):
        return None if self.isolated else getattr(self.log, "demo", None)

    def __call__(self, event, **row):
        if event == "ack":
            self.limited = row.get("code") == "OPSP0008"
        if event == "timeout":
            self.uncertain = True
        if event in ("ack", "release") and row["ok"] and row["key"] == PRIMARY:
            tr = row["tr"]
            if event == "ack":
                self.opened.add(tr)
                self.approved_at[tr] = self.now().strftime("%H%M%S")
            else:
                self.opened.discard(tr)
            self.rows.pop(tr, None)
        if event in ("trade", "book"):
            tr = row["tr"]
            if (tr in self.opened and row["clock"] >= self.approved_at.get(tr, "")
                    and fresh(row, self.now())):
                self.rows[tr].append(row)
                if event == "trade":
                    self.last_tick[tr] = row
            if self.isolated:
                event = "recovery_" + event
        self.log(event, **row)

    def mark(self, event, **data):
        self.log(event, gen=self.gen, full=self.full, **data)

    async def wait(self, seconds, ready=None):
        until = min(self.limit, self.now()+timedelta(seconds=seconds))
        await self.listen(self, until, ready)

    async def request(self, tr, release=False, symbol=PRIMARY):
        if self.now() >= self.limit:
            raise Uncertain()
        ok = await self.change(self, (tr, symbol), release)
        if self.uncertain or (release and not ok):
            raise Uncertain()
        return ok

    async def switch(self, target, until, trades):
        previous = self.active
        if target == previous:
            await self.listen(self, until, None)
            return
        self.rows.clear()
        before = dict(self.last_tick)
        start = time.monotonic_ns()
        deadline = self.now()+timedelta(seconds=12)
        self.mark("switch", tr=target, key=PRIMARY, requested_ns=start, previous=previous)
        accepted = await self.request(target)
        second = KRX, SECONDARY
        if not accepted and self.limited and second in trades:
            self.mark("channel_limit", tr=target, retained=previous)
            await self.wait(0.55)
            await self.request(KRX, True, SECONDARY)
            trades.remove(second)
            await self.wait(0.55)
            start = time.monotonic_ns()
            deadline = self.now()+timedelta(seconds=12)
            self.mark("switch_retry", tr=target, key=PRIMARY, requested_ns=start, previous=previous)
            accepted = await self.request(target)
        reason, latency = "rejected", None
        if accepted:
            # Keep the old lease until a new, post-ACK two-sided book arrives.
            await self.listen(self, min(until, deadline),
                              lambda: bool(self.rows[target]))
            first = self.rows[target][0] if self.rows[target] else None
            if self.now() > min(until, deadline):
                first = None
            if first:
                latency = round((first["received_ns"]-start)/1e6, 3)
                self.mark("book_ready", tr=target, previous=previous, ms=latency, width=first["width"])
                self.active = target
                reason = "ok"
            else:
                reason = "no-fresh-book"
            drop = previous if first else target
            if drop:
                await self.wait(0.55)
                await self.request(drop, True)
        await self.listen(self, until, None)
        counts, gaps = {}, {}
        for tr in CHANNELS if self.full else (KRX,):
            ticks = self.rows[tr]
            counts[NAMES[tr]] = len(ticks)
            if previous and (not ticks or tr not in before) and reason == "ok":
                reason = "no-trade-evidence"
            if tr in before:
                gaps[NAMES[tr]] = gap_count(ordered([before[tr], *ticks]))
        if any(gaps.values()) and reason == "ok":
            reason = "volume-gap"
        self.mark("channel_result", kind="switch" if previous else "initial", tr=target,
                  previous=previous, status=reason, ms=latency, counts=counts, gaps=gaps)

    async def interrupt(self, tr):
        book = tr == KRX_BOOK
        other = KRX if book else KRX_BOOK
        kind = "book" if book else "trade"
        self.rows.clear()
        await self.wait(2, lambda: bool(self.rows[tr] and self.rows[other]))
        prior = self.rows[tr][-1] if self.rows[tr] else None
        self.mark("channel_pause", tr=tr, kind=kind)
        await self.request(tr, True)
        if not book and prior:
            prior = self.last_tick[KRX]
        peer_before = self.rows[other][-1] if self.rows[other] else None
        self.rows.clear()
        await self.wait(2)
        during = len(self.rows[other])
        self.mark("channel_resume", tr=tr, kind=kind, during=during)
        if not await self.request(tr):
            self.mark("channel_result", kind=kind, tr=tr, status="rejected", during=during)
            return False
        continuing = self.rows.pop(other, [])
        extra = {}
        if book:
            await self.wait(5, lambda: bool(self.rows[tr] and self.rows[other]))
            status = "ok" if self.rows[tr] else "no-fresh-book"
            if peer_before:
                extra["gaps"] = gap_count(ordered([peer_before, *continuing, *self.rows[other]]))
                if extra["gaps"]:
                    status = "volume-gap"
        else:
            # Read the socket while the REST request runs. Never use a pre-ACK tick.
            task = asyncio.create_task(self.snapshot())
            try:
                await self.wait(6, task.done)
                try:
                    if not task.done():
                        raise asyncio.TimeoutError()
                    volume = task.result()
                except Exception as exc:
                    self.mark("channel_result", kind=kind, tr=tr, status="rest-unavailable",
                              reason=type(exc).__name__, during=during)
                    return True
            finally:
                if not task.done():
                    task.cancel()
                await asyncio.gather(task, return_exceptions=True)
            buffer = self.rows.pop(tr, [])
            self.mark("volume_fence", tr=tr, cumulative=volume, buffered=len(buffer))
            await self.wait(5)
            status, skipped = join(volume, buffer, self.rows[tr])
            if prior and volume < prior["cumulative"]:
                status = "rest-regressed"
            extra = dict(volume=volume, buffered=len(buffer), duplicates=skipped)
        if status == "ok" and (not prior or not peer_before or not during or not self.rows[other]):
            status = "insufficient-evidence"
        self.mark("channel_result", kind=kind, tr=tr, status=status, during=during,
                  after=len(self.rows[other]), **extra)
        return True

    async def run(self, start, stop, trades):
        self.limit = stop + timedelta(seconds=35) if self.full else stop
        # Only the split trial needs B's slot unconditionally.
        second = KRX, SECONDARY
        try:
            if not self.full:
                await self.wait(6)
            step, rounds = (50, 10) if self.full else (4, 4)
            origin = start if self.full else self.now()
            for i in range(rounds):
                until = origin + timedelta(seconds=(i+1)*step)
                if (until-self.now()).total_seconds() < 3:
                    continue
                if not self.full and second in trades:
                    await self.request(KRX, True, SECONDARY)
                    trades.remove(second)
                    await self.wait(0.55)
                await self.switch(tuple(BOOKS)[i % 3], until, trades)
            if self.active == KRX_BOOK and (stop-self.now()).total_seconds() > 15:
                if not await self.interrupt(KRX_BOOK):
                    self.active = None
            if self.full:
                await self.listen(self, stop, None)
            if self.active == KRX_BOOK and (self.limit-self.now()).total_seconds() > 10:
                self.isolated = True
                if not await self.interrupt(KRX):
                    trades.remove((KRX, PRIMARY))
            if self.active:
                await self.request(self.active, True)
            # Keep every in-flight frame during teardown out of the comparison
            # and demo stream once the KRX trade interruption has started.
            if self.isolated:
                for pair in list(trades):
                    await self.request(pair[0], True, pair[1])
                    trades.remove(pair)
            return True
        except Uncertain:
            self.mark("channel_abort", reason="uncertain-or-deadline")
            return False


def results(records):
    out = ["\nA · 동적 호가 전환 및 채널 독립 복구 실측 (동일 소켓, 공개 시세)"]
    names = {"initial": "최초", "switch": "전환", "book": "KRX 호가 복구", "trade": "KRX 체결 복구"}
    reasons = {"no-trade-evidence": "체결 표본 부족", "volume-gap": "누적량 불연속",
               "no-fresh-book": "유효 호가 미수신", "no-live-tick": "기준량 이후 체결 없음",
               "insufficient-evidence": "중단 전후 또는 반대 채널 표본 부족",
               "rejected": "구독 거절", "rest-unavailable": "REST 기준값 없음",
               "rest-regressed": "REST 누적량 역행"}
    cycles = defaultdict(list)
    confirmed = set()
    pending = Counter()
    for r in records:
        g, full = r["gen"], r["full"]
        mode = "3시장" if full else "KRX 체결만 유지한 축소 실험"
        if r["event"] in ("switch", "channel_pause"):
            pending[g] += 1
            continue
        if r["event"] == "channel_abort":
            out.append(f"  연결 {g} · 승인 불명 또는 시간 초과 · 판정 보류")
            continue
        pending[g] -= 1
        kind, status = r["kind"], r["status"]
        label = "관측 성공" if status == "ok" else "보류 · "+reasons.get(status, status)
        if kind in ("initial", "switch"):
            source = NAMES[BOOKS[r["previous"]]] if r["previous"] else "시작"
            target = NAMES[BOOKS[r["tr"]]]
            latency = f"{r['ms']}ms" if r["ms"] is not None else "미관측"
            detail = f"{source}→{target} {latency} / 체결 {r['counts']} / 누적량 불연속 {r['gaps']}"
            if full:
                history = cycles[g]
                history.append(target if status == "ok" else None)
                if history[-4:] == ["KRX", "NXT", "통합", "KRX"]:
                    confirmed.add("switch")
        else:
            peer = "체결" if kind == "book" else "호가"
            detail = f"중단 중 {peer} {r['during']}건 / 재승인 후 {r.get('after', 0)}건"
            if "gaps" in r:
                detail += f" / 체결 누적량 불연속 {r['gaps']}건"
            if "volume" in r:
                detail += f" / REST {r['volume']}주 / 버퍼 {r['buffered']}건 / 기준 이하 제외 {r['duplicates']}건"
            if status == "ok":
                confirmed.add(kind)
        out.append(f"  연결 {g} · {mode} · {names[kind]} {label} · {detail}")
    if any(pending.values()):
        out.append("  미완료 실험 있음 · 단절·종료 경계 판정 보류")
    for k, title in [("switch", "3시장 체결 유지 및 호가 왕복"), ("book", names["book"]), ("trade", names["trade"])]:
        out.append("  "+title+(" · 성공 표본 있음" if k in confirmed else " · 판정 보류"))
    out.append("채널만 해제·재등록한 실측. 실제 WTS의 주문 판단이나 전체 소켓 장애 복구는 별도 검증.")
    return out
