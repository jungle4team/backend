"""A owns its quote subscriptions. Only the Python collector can write to KIS."""
import asyncio
import time
from freshness import Recorder
from collections import Counter
from datetime import timedelta
import json
from pathlib import Path
import tempfile

from recovery import checkpoint, KRX_BOOK
from trades import BOOKS, CHANNELS, KRX, PRIMARY

ROOT = Path(__file__).resolve().parent / ".java-a"
MARKETS = dict(KRX="J", NXT="NX", INTEGRATED="UN")
BOOK = dict(zip(MARKETS, BOOKS))
CYCLE = ("KRX", "NXT", "INTEGRATED", "KRX")


async def start_java(pair):
    jdk = Path((ROOT / "jdk").read_text().strip())
    agent, = (ROOT / "lib").glob("mockito-core-*.jar")
    # No inherited app keys, JVM options, network listeners or command-line secrets.
    return await asyncio.create_subprocess_exec(
        str(jdk / "bin/java"), "-Xmx192m", "-javaagent:"+str(agent),
        "-cp", str(ROOT)+":"+str(ROOT / "lib" / "*"), "com.stock.api.kis.JavaFeedTrial",
        "pair" if pair else "chart", env={"LANG": "en_US.UTF-8", "TMPDIR": tempfile.gettempdir()},
        stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL)


class Trial:
    def __init__(self, log, gen, pair):
        self.log, self.gen, self.pair = log, gen, pair
        self.active, self.pending = set(), None
        self.phase, self.step = "start", 0
        self.passed, self.held = set(), Counter()
        self.last, self.baseline, self.previous = {}, {}, {}
        self.rest = Counter()
        self.book_seen_during_gap = False

    def __call__(self, event, **row):
        if event in ("ack", "release", "timeout"):
            self.log("java_"+event, **row)
        elif event not in ("trade", "book"):
            self.log(event, **row)

    def mark(self, event, **row):
        self.log("java_"+event, gen=self.gen, **row)

    def wire(self, msg):
        tr, operation = msg["tr"], msg["type"]
        allowed = (KRX, KRX_BOOK) if self.pair else (*CHANNELS, *BOOKS)
        if (self.pending or tr not in allowed or msg["symbol"] != PRIMARY or operation not in ("1", "2")
                or (tr in self.active) != (operation == "2")):
            raise ValueError("unexpected subscription")
        if operation == "2" and (tr in CHANNELS or self.step == 0
                or tr != BOOK[CYCLE[self.step-1]] or BOOK[CYCLE[self.step]] not in self.active):
            raise ValueError("unexpected release")
        self.pending = (tr, operation == "2")

    def hold(self, tr):
        if self.phase == "mute-book" and tr == KRX_BOOK:
            self.held["book"] += 1
            return True
        if self.phase == "drop-trade" and tr == KRX:
            self.held["trade"] += 1
            self.phase = "await-gap"
            return True
        return False

    def observe(self, s):
        self.last = s
        if s["faults"] or s["state"] in ("REJECTED", "TIMED_OUT", "NO_CAPACITY"):
            raise ValueError("provider rejected or mixed channels")
        v = CYCLE[self.step]
        ready = s["state"] in ("PAIR", "READY") and s["venue"] == v
        if self.phase == "start":
            if s["gaps"]:
                raise ValueError("trade discontinuity before controlled drop")
            expected = {KRX, KRX_BOOK} if self.pair else set(CHANNELS) | {BOOK[v]}
            markets = ["KRX"] if self.pair else MARKETS
            if (not ready or self.pending or self.active != expected or (v == "KRX" and not s["can"])
                    or any(s["trades"].get(k,0) <= self.previous.get(k,0) for k in markets)):
                return
            self.mark("ready", venue=v, trades=s["trades"], book_generation=s["bookGen"])
            self.previous = s["trades"]
            if not self.pair:
                if self.step < 3:
                    self.step += 1
                    return "select "+CYCLE[self.step]
                self.passed.add("switch")
            self.baseline = s
            self.phase = "mute-book"
            self.mark("mute_book")
            return
        base = self.baseline
        if base["tradeGen"] != s["tradeGen"] or base["bookGen"] != s["bookGen"]:
            raise ValueError("unrelated lease changed")
        if self.phase == "mute-book":
            if (self.held["book"] and not s["can"] and (self.pair or s["state"] == "STALE")
                    and s["trades"]["KRX"] > base["trades"]["KRX"] and s["gaps"] == base["gaps"]):
                self.phase = "resume-book"
                self.mark("book_stale", held=self.held["book"])
        elif self.phase == "resume-book":
            if ready and s["can"] and s["books"] > base["books"] and s["gaps"] == base["gaps"]:
                self.passed.add("book")
                self.phase, self.baseline = "drop-trade", s
                self.rest_before = self.rest["KRX"]
                self.mark("drop_trade")
        elif self.phase == "await-gap":
            if s["gaps"] > base["gaps"] and s["blocked"] > base["blocked"] and not s["can"]:
                if ready and s["books"] > base["books"]:
                    self.book_seen_during_gap = True
            if (self.book_seen_during_gap and self.rest["KRX"] > self.rest_before and ready and s["can"]
                    and s["trades"]["KRX"] > base["trades"]["KRX"]):
                self.passed.add("trade")
                self.phase = "complete"

    async def drive(self, ws, approval, proc, api, headers, day):
        jobs, rest_tasks = {}, {}
        def spawn(name, coro):
            jobs[asyncio.create_task(coro)] = name

        async def send(line):
            proc.stdin.write((line+"\n").encode())
            await asyncio.wait_for(proc.stdin.drain(), 1)

        async def snapshot(venue):
            volume = await asyncio.to_thread(checkpoint, api.REST, headers, day, MARKETS[venue])
            # Keep reading WS while checking whether fresh books still flow during recovery.
            if venue == "KRX" and self.phase == "await-gap":
                for _ in range(20):
                    if self.book_seen_during_gap:
                        break
                    await asyncio.sleep(.1)
            return volume

        async def inbound(raw):
            if isinstance(raw, bytes):
                raw = raw.decode()
            if raw.startswith(api.QUOTE_PREFIXES):
                tr = raw.split("|", 2)[1]
                if tr in self.active and isinstance(getattr(self.log, "timing", None), Recorder) and tr in (KRX, KRX_BOOK):
                    # Observe before Java's deliberate drop. Never append the experiment to demo playback.
                    self.log.demo.receive(raw, self.gen, api.now(), time.monotonic_ns(), timing_only=True)
                if tr in self.active and not self.hold(tr):
                    if "\n" in raw or "\r" in raw or len(raw) > 1048576:
                        raise ValueError("bad quote")
                    await send(raw)
                return
            tr, drop = self.pending or (None, False)
            try:
                ok = await api.receive(ws, (tr, PRIMARY) if tr else None, self.gen, self, drop, raw)
            except api.SubscriptionLimit:
                return "limit"
            if ok is None:
                return
            if not ok:
                return "rejected"
            self.pending = None
            if drop:
                self.active.remove(tr)
            else:
                self.active.add(tr)
            # Only forward the public fields of a verified matching ACK.
            await send(json.dumps(dict(header=dict(tr_id=tr, tr_key=PRIMARY),
                                       body=dict(rt_cd="0", msg_cd="OPSP0001" if drop else "OPSP0000"))))

        spawn("socket", ws.recv())
        spawn("child", proc.stdout.readline())
        spawn("poll", asyncio.sleep(.2))
        try:
            while self.phase != "complete":
                done, _ = await asyncio.wait(jobs, return_when=asyncio.FIRST_COMPLETED)
                for job in done:
                    name = jobs.pop(job)
                    data = job.result()
                    if name == "socket":
                        outcome = await inbound(data)
                        if outcome:
                            if not self.pending[1]:
                                self.pending = None
                            return outcome
                        spawn(name, ws.recv())
                    elif name == "poll":
                        await send("status")
                        spawn(name, asyncio.sleep(.2))
                    elif name == "child":
                        if not data:
                            return "process-exit"
                        msg = json.loads(data)
                        op = msg["op"]
                        if op == "wire":
                            self.wire(msg)
                            tr, drop = self.pending
                            await api.send_request(ws, approval, tr, PRIMARY, drop)
                        elif op == "snapshot":
                            venue, seq = msg["venue"], msg["id"]
                            if venue not in MARKETS or not isinstance(seq, int) or seq > 20:
                                raise ValueError("snapshot limit")
                            rest_tasks[seq] = venue
                            spawn(seq, snapshot(venue))
                        elif op == "status":
                            command = self.observe(msg)
                            if command:
                                await send(command)
                        else:
                            return "provider-abort"
                        spawn(name, proc.stdout.readline())
                    else:
                        venue = rest_tasks.pop(name)
                        self.rest[venue] += 1
                        self.mark("snapshot", venue=venue, volume=data)
                        await send(f"rest {name} {data}")
            return "complete"
        finally:
            for job in jobs:
                job.cancel()
            await asyncio.gather(*jobs, return_exceptions=True)


class Window:
    def __init__(self, start, headers, api):
        self.start, self.headers, self.api = start, headers, api
        self.used = False

    async def run(self, ws, approval, gen, log, pair=False, deadline=None):
        if self.used:
            return True
        self.used = True
        trial = Trial(log, gen, pair)
        proc = None
        reason = "incomplete"
        try:
            revision = (ROOT / "revision").read_text().strip()
            trial.mark("start", pair=pair, revision=revision)
            if not self.headers:
                reason = "no-rest-session"
                return True
            proc = await start_java(pair)
            stop = deadline or self.start+timedelta(minutes=2)
            duration = max(0, (stop-self.api.now()).total_seconds())
            reason = await asyncio.wait_for(trial.drive(ws, approval, proc, self.api, self.headers,
                                                       self.start.strftime("%Y%m%d")), duration)
        except asyncio.TimeoutError:
            reason = "deadline"
        except Exception as exc:
            reason = type(exc).__name__
        finally:
            if proc:
                if proc.returncode is None:
                    proc.stdin.close()
                    try:
                        await asyncio.wait_for(proc.wait(), 1)
                    except asyncio.TimeoutError:
                        proc.kill()
                        await proc.wait()
            trial.mark("result", pair=pair, reason=reason, passed=sorted(trial.passed),
                       phase=trial.phase, held=dict(trial.held), rest=dict(trial.rest), status=trial.last)
        if pair:
            # The exclusive three-slot socket exits its context immediately afterwards.
            return True
        if trial.pending:
            return False
        for tr in sorted(trial.active):
            if await self.api.change(ws, approval, [(tr, PRIMARY)], gen, trial, release=True, strict=True) != 1:
                return False
        return True

    async def monitor(self, ws, approval, gen, log):
        if not self.used and self.api.now() < self.start+timedelta(minutes=1):
            await self.api.listen(ws, gen, log, self.start)
            if not await self.run(ws, approval, gen, log):
                return "restore"
        if isinstance(getattr(log, "timing", None), Recorder):
            return await self.api.sample_later(ws, approval, gen, log)
        await self.api.listen(ws, gen, log)


def summary(records):
    out = ["\nJava A · KisMarketProvider 장중 통합 검증"]
    for row in records:
        if row["event"] == "java_start":
            out.append(f"  연결 {row['gen']} · {row['revision']} · "+("KRX 축소" if row["pair"] else "세 시장"))
        if row["event"] == "java_result":
            out.append(f"  종료 {row['reason']} / 단계 {row['phase']} / Java 전달 차단 {row['held']} / REST {row['rest']}")
            for key, label in [("switch","체결 유지 및 호가 왕복"), ("book","호가 만료·복구 중 체결 유지"),
                               ("trade","체결 누락·REST 복구 중 호가 유지")]:
                out.append(f"  {label} · "+("성공 표본 있음" if key in row["passed"] else "판정 보류"))
    if not any(r["event"] == "java_result" for r in records):
        out.append("  완료 기록 없음 · 판정 보류")
    out.append("한투 연결과 REST 전송은 Python이 담당. Java 수신 경로에만 장애를 주입함. 주문은 전송하지 않음.")
    return out
