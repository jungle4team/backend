"""KRX 장운영정보 2종목 + 영업일자 VI 1건. --live에서만 실전 시세 조회."""
import argparse
import asyncio
from collections import Counter
from datetime import datetime, timedelta, timezone
import json
import os
from pathlib import Path
import re
import sys
import java_trial
import freshness
import time

from report import summarize
from trades import CHANNELS, trade_rows, KRX, PRIMARY, SECONDARY, BOOKS, book_rows
from overlap import poll_minutes
from demo import Tape, DEMO_PLAN, SYMBOLS
from recovery import Trial, checkpoint

ROOT = Path(__file__).resolve().parent
KST = timezone(timedelta(hours=9))
REST = "https://openapi.koreainvestment.com:9443"
SOCKET = "ws://ops.koreainvestment.com:21000"
MARKET, VI = "H0STMKO0", "H0STVIC0"
QUOTE_PREFIXES = tuple(f"0|{tr}|" for tr in (*CHANNELS, *BOOKS))


def now():
    return datetime.now(KST)


def credentials():
    path = ROOT / ".env"
    values = {}
    if path.is_file():
        for line in path.read_text(encoding="utf-8-sig").splitlines():
            name, _, value = line.partition("=")
            if name.strip() in ("KIS_APP_KEY", "KIS_APP_SECRET"):
                values[name.strip()] = value.strip().strip("\"'")
    pair = [os.getenv(k) or values.get(k) for k in ("KIS_APP_KEY", "KIS_APP_SECRET")]
    if not all(pair):
        raise SystemExit(f"KIS_APP_KEY, KIS_APP_SECRET 환경변수 또는 {path} 확인")
    return pair


def auth(key, secret, rest=False):
    import requests
    endpoint, field, result = (("tokenP", "appsecret", "access_token") if rest
                               else ("Approval", "secretkey", "approval_key"))
    r = requests.post(REST + "/oauth2/" + endpoint, timeout=10, allow_redirects=False,
                      json={"grant_type": "client_credentials", "appkey": key, field: secret})
    r.raise_for_status()
    token = r.json().get(result)
    if not token:
        raise ValueError("authentication")
    return token


def params(day):
    return dict(FID_DIV_CLS_CODE="0", FID_COND_SCR_DIV_CODE="20139", FID_MRKT_CLS_CODE="0",
                FID_INPUT_ISCD="", FID_RANK_SORT_CLS_CODE="0", FID_INPUT_DATE_1=day,
                FID_TRGT_CLS_CODE="", FID_TRGT_EXLS_CLS_CODE="")


def fetch_rest(day, headers):
    import requests
    r = requests.get(REST + "/uapi/domestic-stock/v1/quotations/inquire-vi-status",
                     headers=headers, params=params(day), timeout=8, allow_redirects=False)
    r.raise_for_status()
    return r.json()


def vi_row(day, symbol, state, start, end, kind):
    return dict(day=day.strip(), symbol=symbol.strip(), state=state.strip(),
                start=start.strip(), end=end.strip(), kind=kind.strip())


def rest_rows(data):
    if data.get("rt_cd") != "0" or not isinstance(data.get("output"), list):
        raise ValueError("REST response")
    return [vi_row(r["bsop_date"], r["mksc_shrn_iscd"], r["vi_cls_code"],
                   r["cntg_vi_hour"], r.get("vi_cncl_hour") or "", r["vi_kind_code"])
            for r in data["output"]]


def decode(raw):
    flag, tr, count, body = raw.split("|", 3)
    if flag != "0" or tr not in (MARKET, VI, *CHANNELS, *BOOKS):
        raise ValueError("unexpected channel")
    n = int(count)
    fields = body.split("^")
    # Some examples omit EXCH_CLS_CODE. Keep the full market row layout when available.
    widths = (15,) if tr == VI else (11, 10)
    if not 1 <= n <= 1000:
        raise ValueError("count")
    if tr in BOOKS:
        for row in book_rows(tr, fields, n):
            yield "book", row
        return
    if tr in CHANNELS:
        for row in trade_rows(tr, fields, n):
            yield "trade", row
        return
    if fields[-1] == "" and len(fields) not in [n*w for w in widths]:
        fields.pop()
    if len(fields) % n or len(fields)//n not in widths:
        raise ValueError("layout")
    width = len(fields)//n
    for i in range(0, len(fields), width):
        row = fields[i:i+width]
        if tr == VI:
            yield "vi", vi_row(row[0], row[1], row[4], row[6], row[5], row[7])
        else:
            yield "market", dict(symbol=row[0].strip(), halt=row[1], market=row[3].strip(),
                                 expected=row[4].strip(), status=row[7], vi=row[8],
                                 exchange=row[10] if width == 11 else "", width=width)


def plan(day, symbols):
    return [(VI, day)] + [(MARKET, s) for s in symbols]


class Journal:
    def __init__(self, path, demo=None):
        self.file = path.open("x", encoding="utf-8", buffering=1)
        self.counts = Counter()
        self.demo = demo
        self.demo_only = False
        self.demo_uncertain = False
        self.timing_only = False
        self.timing = None

    def __call__(self, event, **data):
        if self.demo_only and event in ("ack", "release", "timeout"):
            if event == "timeout":
                self.demo_uncertain = True
            event = "demo_" + event
        if self.timing:
            self.timing.boundary(event, data)
        stamp = now().isoformat(timespec="milliseconds")
        self.counts[event] += 1
        print(json.dumps(dict(at=stamp, event=event, **data), ensure_ascii=False), file=self.file)
        if event in ("ack", "release", "error", "disconnect", "market", "connected", "timeout", "mode"):
            print(stamp[11:19], event, data, flush=True)


async def poll_rest(day, key, secret, interval, log, minute_window=None, price_headers=None):
    try:
        token = await asyncio.to_thread(auth, key, secret, True)
    except Exception as e:
        log("error", stage="REST token", reason=type(e).__name__)
        return
    headers = {"authorization": "Bearer "+token, "appkey": key, "appsecret": secret,
               "tr_id": "FHPST01390000", "custtype": "P", "content-type": "application/json"}
    if price_headers is not None:
        price_headers.update(headers)
    tasks = [asyncio.create_task(poll_vi(day, headers, interval, log))]
    if minute_window:
        tasks.append(asyncio.create_task(poll_minutes(REST, headers, minute_window, now, log)))
    try:
        await asyncio.gather(*tasks)
    finally:
        for task in tasks:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)


async def poll_vi(day, headers, interval, log):
    failures = 0
    while True:
        try:
            data = await asyncio.to_thread(fetch_rest, day, headers)
            if data.get("rt_cd") != "0":
                code = str(data.get("msg_cd", ""))
                log("error", stage="REST VI", reason=code if re.fullmatch("[A-Z0-9]{1,16}", code) else "rejected")
                failures += 1
                await asyncio.sleep(min(120, interval * 2**min(failures, 4)))
                continue
            rows = rest_rows(data)
            log("rest", rows=rows)
            failures = 0
        except Exception as e:
            failures += 1
            log("error", stage="REST VI", reason=type(e).__name__)
        await asyncio.sleep(min(120, interval * 2**min(failures, 4)))


class SubscriptionLimit(Exception):
    pass


async def receive(ws, pending, gen, log, release=False, raw=None):
    if raw is None:
        raw = await ws.recv()
    received_ns = time.monotonic_ns()
    if isinstance(raw, bytes):
        raw = raw.decode("utf-8")
    if raw.startswith("{"):
        msg = json.loads(raw)
        head, body = msg.get("header", {}), msg.get("body", {})
        tr = head.get("tr_id", "")
        if tr == "PINGPONG":
            await ws.pong(raw.encode())
            log("heartbeat", gen=gen)
            return None
        pair = (tr, head.get("tr_key", ""))
        code = body.get("msg_cd", "")
        if not re.fullmatch(r"[A-Z0-9]{1,16}", str(code)):
            code = "UNKNOWN"
        if (pending and not release and pending[0] in (*CHANNELS, *BOOKS) and tr in ("", pending[0])
                and pair[1] in ("", pending[1]) and code == "OPSP0008"):
            log("ack", gen=gen, tr=pending[0], key=pending[1], ok=False, code=code)
            raise SubscriptionLimit()
        if pending is None or pair != pending:
            log("error", gen=gen, stage="unmatched ACK", reason=code)
            if pending and tr == pending[0] and not pair[1] and body.get("rt_cd") != "0":
                return False
            return None
        ok = body.get("rt_cd") == "0" and code == ("OPSP0001" if release else "OPSP0000")
        log("release" if release else "ack", gen=gen, tr=tr, key=pair[1], ok=ok, code=code)
        return ok
    demo = getattr(log, "demo", None)
    quote = demo is not None and raw.startswith(QUOTE_PREFIXES)
    if quote:
        at = now()
        if log.demo_only:
            demo.receive(raw, gen, at, received_ns, log.timing_only)
            return None
    try:
        for event, row in decode(raw):
            if event in ("trade", "book"):
                row["received_ns"] = received_ns
                row["decode_ns"] = time.monotonic_ns() - received_ns
            log(event, gen=gen, **row)
    except (ValueError, IndexError):
        log("error", gen=gen, stage="frame", size=len(raw), fields=raw.count("^")+1)
    if quote:
        demo.receive(raw, gen, at, received_ns)
    return None


async def send_request(ws, approval, tr, key, release):
    await ws.send(json.dumps({
        "header": {"approval_key": approval, "custtype": "P", "tr_type": "2" if release else "1",
                   "content-type": "utf-8"},
        "body": {"input": {"tr_id": tr, "tr_key": key}}}))


async def change(ws, approval, subscriptions, gen, log, release=False, strict=False):
    accepted = 0
    for index, (tr, key) in enumerate(subscriptions):
        await send_request(ws, approval, tr, key, release)
        deadline = time.monotonic()+10
        while True:
            try:
                ok = await asyncio.wait_for(receive(ws, (tr, key), gen, log, release),
                                            max(0, deadline-time.monotonic()))
            except asyncio.TimeoutError:
                log("timeout", gen=gen, tr=tr, key=key)
                ok = False
                break
            if ok is not None:
                accepted += int(ok)
                break
        if strict and not ok:
            break
        if index+1 < len(subscriptions) or not strict:
            await asyncio.sleep(0.55)
    return accepted


async def listen(ws, gen, log, until=None, ready=None):
    while until is None or now() < until:
        if ready and ready():
            return
        wait = 120 if until is None else min(120, max(0, (until-now()).total_seconds()))
        try:
            await asyncio.wait_for(receive(ws, None, gen, log), wait)
        except asyncio.TimeoutError:
            if until is None or now() < until:
                raise


async def check_switches(ws, approval, gen, log, window, trades, solo, snapshot=None):
    """Keep A's trade feeds running while switching one top-of-book subscription."""
    start, stop = window
    second = (KRX, SECONDARY)

    async def toggle(pair, release=False):
        if not release and now() >= stop:
            return False
        try:
            return await change(ws, approval, [pair], gen, log, release, strict=True) == 1
        except SubscriptionLimit:
            return False

    # In a 3-slot session preserve the full comparable minutes through 10:08.
    # Never assume more capacity if the second symbol is refused.
    multi = not solo and await toggle(second)
    if not multi:
        log("mode", gen=gen, mode="split")
        await listen(ws, gen, log, stop-timedelta(seconds=50))
        if now() >= stop:
            return True
        for pair in list(trades[1:]):
            if not await toggle(pair, release=True):
                return False
            trades.remove(pair)
        if not await toggle(second):
            return False
    trades.append(second)
    log("mode", gen=gen, mode="parallel" if multi else "pair-only")
    if snapshot is not None:
        async def request(trial, pair, release):
            try:
                return await change(ws, approval, [pair], gen, trial, release, strict=True) == 1
            except SubscriptionLimit:
                return False

        async def drain(trial, until, ready):
            await listen(ws, gen, trial, until, ready)

        return await Trial(gen, log, now, request, drain, snapshot, multi).run(start, stop, trades)

    # One book at a time. Each rotation is anchored to the wall clock to avoid
    # firing catch-up subscriptions on reconnect or after the laptop wakes.
    step, rounds = (50, 10) if multi else (11, 4)
    origin = start if multi else stop-timedelta(seconds=50)
    for i in range(rounds):
        deadline = origin + timedelta(seconds=(i+1)*step)
        if min(stop, deadline) - now() < timedelta(seconds=4):
            continue
        book = (tuple(BOOKS)[i % 3], PRIMARY)
        log("switch", gen=gen, tr=book[0], key=PRIMARY, requested_ns=time.monotonic_ns())
        if not await toggle(book):
            log("mode", gen=gen, mode="book-unavailable")
            break
        await listen(ws, gen, log, deadline)
        if not await toggle(book, release=True):
            return False
    return True


async def record_morning(ws, approval, gen, log, until, pairs=DEMO_PLAN):
    """Use spare slots only. Release every accepted demo pair before the comparison."""
    active = []
    log.demo_only = True
    try:
        for pair in pairs:
            if now() >= until:
                break
            try:
                if await change(ws, approval, [pair], gen, log, strict=True) != 1:
                    if log.demo_uncertain:
                        return False
                    break
            except SubscriptionLimit:
                log("mode", gen=gen, mode="demo-limit", active=len(active))
                break
            active.append(pair)
            await listen(ws, gen, log, min(until, now()+timedelta(seconds=0.55)))
        log("mode", gen=gen, mode="demo", active=len(active))
        if active:
            await listen(ws, gen, log, until)
            released = await change(ws, approval, active, gen, log, release=True, strict=True)
            if released != len(active):
                return False
        return True
    finally:
        log.demo_only = False


async def sample_later(ws, approval, gen, log):
    """After Java has released its channels, reuse only spare slots on this socket."""
    pairs = [(tr, symbol) for symbol in SYMBOLS for tr in (KRX, "H0STASP0")]
    for hour, minute, length in ((11, 30, 15), (15, 0, 19)):
        start = now().replace(hour=hour, minute=minute, second=0, microsecond=0)
        end = start+timedelta(minutes=length)
        if now() >= end or log.demo_uncertain or log.timing.failed or log.demo.failed:
            continue
        await listen(ws, gen, log, start)
        log.timing_only = True
        try:
            if not await record_morning(ws, approval, gen, log, end, pairs):
                return "restore"
        finally:
            log.timing_only = False
    await listen(ws, gen, log)


async def session(ws, approval, subscriptions, gen, log, window=None, solo=False, check_p0=False, snapshot=None, java=None):
    log("connected", gen=gen)
    if not solo:
        if not await change(ws, approval, subscriptions, gen, log):
            return
        if not window or now() >= window[1]:
            if java:
                return await java.monitor(ws, approval, gen, log)
            await listen(ws, gen, log)
            return
        until = window[0] - timedelta(minutes=2)
        if getattr(log, "demo", None) and not log.demo_uncertain and not log.demo.failed and now() < until:
            if not await record_morning(ws, approval, gen, log, until):
                return "reconnect"
        await listen(ws, gen, log, window[0])
    if now() >= window[1]:
        return "restore"
    trades = [(tr, PRIMARY) for tr in CHANNELS]
    try:
        count = await change(ws, approval, trades, gen, log, strict=True)
    except SubscriptionLimit:
        return "restore" if solo else "solo"
    if count != len(trades):
        return "restore"
    log("mode", gen=gen, mode="solo" if solo else "combined")
    if check_p0 and not await check_switches(ws, approval, gen, log, window, trades, solo, snapshot):
        return "restore"
    if solo and java and not trades and (window[1]-now()).total_seconds() >= 14:
        # Reuse only the unused tail of the existing split interval.
        await java.run(ws, approval, gen, log, pair=True, deadline=window[1])
        return "restore"
    await listen(ws, gen, log, window[1])
    if solo or await change(ws, approval, trades, gen, log, release=True, strict=True) != len(trades):
        return "restore"
    log("mode", gen=gen, mode="monitor")
    if java:
        return await java.monitor(ws, approval, gen, log)
    await listen(ws, gen, log)


async def collect(key, secret, day, symbols, log, window=None, check_p0=False, snapshot=None, java=None):
    import websockets
    gen, delay = 0, 3
    approval = None
    solo = False
    while True:
        gen += 1
        started = time.monotonic()
        action = None
        try:
            if not approval:
                approval = await asyncio.to_thread(auth, key, secret)
            async with websockets.connect(SOCKET, ping_interval=None, open_timeout=10,
                                          close_timeout=2) as ws:
                if window and now() >= window[1]:
                    window, solo = None, False
                action = await session(ws, approval, plan(day, symbols), gen, log, window, solo, check_p0, snapshot, java)
                if not action:
                    log("error", stage="no approved subscriptions", gen=gen)
                    return
                # Leave the socket context before starting a different subscription set.
                log("mode", gen=gen, mode=action)
                solo = action == "solo"
                if action == "restore":
                    window = None
        except (OSError, asyncio.TimeoutError, websockets.WebSocketException) as e:
            closed = getattr(e, "rcvd", None)
            log("error", stage="WS", gen=gen, reason=type(e).__name__,
                code=getattr(closed, "code", None))
        finally:
            log("disconnect", gen=gen)
        if action:
            await asyncio.sleep(2)
            delay = 3
            continue
        if time.monotonic()-started > 180:
            delay = 3
        await asyncio.sleep(delay)
        delay = min(delay*2, 60)


async def monitor(stop, log):
    while now() < stop:
        await asyncio.sleep(min(60, max(0, (stop-now()).total_seconds())))
        print(f"{now():%H:%M:%S} 장운영 {log.counts['market']} / VI {log.counts['vi']} "
              f"/ 체결 {log.counts['trade']} / REST 성공 {log.counts['rest']} / 오류 {log.counts['error']}", flush=True)


async def run(keys, stop, symbols, interval, log, compare_trades=False, check_overlap=False, check_p0=False, check_recovery=False, check_java=False):
    day = stop.strftime("%Y%m%d")
    window = None
    check_recovery = check_recovery or check_java
    price_headers = {}
    java = java_trial.Window(stop.replace(hour=10, minute=12, second=0, microsecond=0),
                             price_headers, sys.modules[__name__]) if check_java else None
    async def snapshot():
        if not price_headers or now().strftime("%Y%m%d") != day:
            raise ValueError("no REST session")
        return await asyncio.to_thread(checkpoint, REST, price_headers, day)
    check_p0 = check_p0 or check_recovery
    check_overlap = check_overlap or check_p0
    if compare_trades or check_overlap:
        window = tuple(stop.replace(hour=10, minute=m, second=0, microsecond=0) for m in (0, 10))
    log("start", day=day, symbols=symbols, interval=interval, stop=stop.isoformat(),
        compare_trades=bool(window), check_overlap=check_overlap, check_p0=check_p0, check_recovery=check_recovery,
        check_java=check_java, check_freshness=bool(getattr(log, "timing", None)))
    ws = asyncio.create_task(collect(*keys, day, symbols, log, window, check_p0, snapshot if check_recovery else None, java))
    timer = asyncio.create_task(monitor(stop, log))
    async def delayed_rest():
        # Stagger the REST token request and WS approval request.
        await asyncio.sleep(1.2)
        await poll_rest(day, *keys, interval, log, window if check_overlap else None, price_headers)
    rest = asyncio.create_task(delayed_rest())
    try:
        await asyncio.wait([ws, timer], return_when=asyncio.FIRST_COMPLETED)
        if ws.done():
            await ws
            raise RuntimeError("No subscriptions")
    finally:
        for task in (ws, timer, rest):
            task.cancel()
        await asyncio.gather(ws, timer, rest, return_exceptions=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--live", action="store_true", help="실전 시세 수집 시작")
    group.add_argument("--report", type=Path, help="기존 events.jsonl 재분석 (오프라인)")
    parser.add_argument("--symbols", nargs=2, default=["005930", "247540"])
    parser.add_argument("--compare-trades", action="store_true", help="10:00~10:10 삼성전자 체결가 3종 비교")
    parser.add_argument("--check-overlap", action="store_true", help="체결가 3종 비교와 REST 분봉 중복량 검증")
    parser.add_argument("--check-p0", action="store_true", help="다중 종목·체결 비교·REST 분봉·호가 전환")
    parser.add_argument("--check-recovery", action="store_true", help="P0와 함께 동적 호가 전환 및 단일 채널 재구독 검증")
    parser.add_argument("--check-java", action="store_true", help="기존 한투 연결로 Java A 장중 통합 검증")
    parser.add_argument("--record-demo", action="store_true", help="여유 구독과 비교 구간을 demo.jsonl에 저장")
    parser.add_argument("--check-freshness", action="store_true", help="KRX 밀리초 기록과 종료 후 오프라인 장애 주입 비교")
    parser.add_argument("--until", default="15:40", help="당일 종료 시각 KST")
    parser.add_argument("--interval", type=int, default=10, help="REST 조회 간격 5~60초")
    args = parser.parse_args()
    if args.report:
        print(summarize(args.report))
        if (args.report.parent / freshness.TRACE).is_file():
            print(freshness.summarize(args.report.parent))
        return
    if not args.live:
        parser.print_help()
        return
    if args.check_freshness:
        args.check_java = args.record_demo = True
    args.check_recovery = args.check_recovery or args.check_java
    args.check_p0 = args.check_p0 or args.check_recovery
    if args.record_demo and not args.check_p0:
        parser.error("--record-demo requires --check-p0")
    if len(set(args.symbols)) != 2 or not all(re.fullmatch("[0-9]{6}", s) for s in args.symbols):
        parser.error("서로 다른 6자리 KRX 종목코드 두 개를 지정하세요.")
    if not 5 <= args.interval <= 60:
        parser.error("REST 간격은 5~60초입니다.")
    try:
        until = datetime.strptime(args.until, "%H:%M").time()
    except ValueError:
        parser.error("--until HH:MM")
    start = now()
    stop = datetime.combine(start.date(), until, tzinfo=KST)
    if start.weekday() >= 5 or start >= stop or start.hour < 7:
        parser.error("거래일 당일 07:00 KST 이후, 종료 시각 전에 시작하세요.")
    keys = credentials()
    out = ROOT / "runs" / start.strftime("%Y%m%d_%H%M%S_%f")
    out.mkdir(mode=0o700, parents=True)
    path = out / "events.jsonl"
    log = Journal(path)
    if args.record_demo:
        try:
            log.demo = Tape(out / "demo.jsonl")
        except OSError:
            print("시연 녹화 파일 생성 실패. 기존 검증은 계속합니다.", flush=True)
    if args.check_freshness and log.demo:
        try:
            log.timing = log.demo.timing = freshness.Recorder(out / freshness.TRACE)
        except OSError:
            print("밀리초 기록 파일 생성 실패. 기존 검증은 계속합니다.", flush=True)
    print(f"실전 시세 조회 전용 · {stop:%H:%M} KST 종료 · Ctrl+C 중간 집계\n{out}", flush=True)
    status = 0
    try:
        asyncio.run(run(keys, stop, args.symbols, args.interval, log, args.compare_trades,
                        args.check_overlap, args.check_p0, args.check_recovery, args.check_java))
    except KeyboardInterrupt:
        log("interrupted")
    except Exception as e:
        status = 1
        log("error", stage="stop", reason=type(e).__name__)
    finally:
        if log.demo:
            log.demo.close()
            log("demo_summary", counts=dict(log.demo.counts), failed=log.demo.failed)
        if log.timing:
            log.timing.close()
        log("end")
        log.file.close()
        summary = summarize(path, out / "overlap.csv" if args.check_overlap or args.check_p0 else None)
        if args.check_freshness:
            if not log.timing or log.timing.failed:
                summary += "\n밀리초 녹화 실패 · 지연 실험 판정 보류\n"
            else:
                try:
                    summary += freshness.summarize(out)
                except Exception as exc:
                    status = 1
                    summary += f"\n시세 지연 분석 오류 {type(exc).__name__} · 판정 보류\n"
        (out / "report.txt").write_text(summary, encoding="utf-8")
        print(summary, out, sep="\n")
    raise SystemExit(status)


if __name__ == "__main__":
    main()
