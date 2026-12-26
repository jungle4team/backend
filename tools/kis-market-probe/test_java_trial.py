"""Real JVM and A classes, with an in-memory KIS transport. No credentials or network."""
import asyncio
from collections import Counter
from datetime import timedelta
import json
import unittest
from unittest.mock import patch, AsyncMock, Mock
from io import StringIO
import java_trial as j
import probe
from test_probe import ack, market
from test_recovery import book, trade, DAY
from trades import BOOKS, CHANNELS, PRIMARY


class Wire:
    def __init__(self, limit):
        self.active = set()
        self.limit = limit
        self.sent = []
        self.volumes = Counter({k:1000 for k in CHANNELS})
        self.queue = asyncio.Queue()
        self.pongs = 0
        self.queue.put_nowait('{"header":{"tr_id":"PINGPONG"}}')
        self.queue.put_nowait("0|H0STMKO0|001|"+market(PRIMARY))

    async def send(self, raw):
        msg = json.loads(raw)
        q = msg["body"]["input"]
        tr = q["tr_id"]
        assert q["tr_key"] == PRIMARY and tr in (*CHANNELS, *BOOKS)
        self.sent.append((msg["header"]["tr_type"], tr))
        if msg["header"]["tr_type"] == "1":
            assert tr not in self.active
            ok = len(self.active)<self.limit
            if ok:
                self.active.add(tr)
            reply = ack(tr, PRIMARY, ok)
        else:
            self.active.remove(tr)
            reply = ack(tr, PRIMARY).replace("OPSP0000","OPSP0001")
        self.queue.put_nowait(reply)

    async def pong(self, raw):
        self.pongs += 1

    async def recv(self):
        return await self.queue.get()

    async def publish(self):
        while True:
            await asyncio.sleep(.05)
            now = probe.now()
            for tr in sorted(self.active):
                t = now.strftime("%H%M%S")
                if tr in BOOKS:
                    raw = book(tr,t)
                else:
                    self.volumes[tr] += 1
                    raw = trade(tr, PRIMARY,t,self.volumes[tr]).replace("^"+DAY+"^","^"+now.strftime("%Y%m%d")+"^")
                self.queue.put_nowait(raw)


class JavaTests(unittest.TestCase):
    async def exercise(self, pair, limit):
        ws = Wire(limit)
        worker = asyncio.create_task(ws.publish())
        events = []
        def log(event, **row):
            events.append(dict(event=event, **row))
        def checkpoint(api, headers, day, market):
            return ws.volumes[dict(zip(j.MARKETS.values(), CHANNELS))[market]]
        window = j.Window(probe.now(), {"appkey":"private"}, probe)
        try:
            with patch("java_trial.checkpoint", checkpoint):
                ok = await window.run(ws, "local", 9, log, pair, probe.now()+timedelta(seconds=19 if pair else 29))
        finally:
            worker.cancel()
            await asyncio.gather(worker, return_exceptions=True)
        self.assertTrue(ok)
        self.assertEqual(ws.pongs, 1)
        self.assertTrue(any(r["event"]=="market" for r in events))
        self.assertNotIn("never-log-this",str(events))
        self.assertNotIn("private",str(events))
        if not pair:
            self.assertFalse(ws.active)
        result = next(r for r in events if r["event"]=="java_result")
        print("Java A", "pair" if pair else "chart", result, flush=True)
        if not limit:
            self.assertEqual(result["reason"],"limit")
            self.assertFalse(result["passed"])
        else:
            self.assertEqual(result["reason"],"complete")
            self.assertEqual(set(result["passed"]), {"trade","book"} if pair else {"trade","book","switch"})
            if not pair:
                self.assertEqual([r["venue"] for r in events if r["event"]=="java_ready"], list(j.CYCLE))
                self.assertEqual([a for a in ws.sent if a[1] in CHANNELS],
                                 [(op,tr) for op in ("1","2") for tr in (CHANNELS if op=="1" else sorted(CHANNELS))])
        return result

    @unittest.skipUnless((j.ROOT / "revision").exists(),"prepare Java A with java/prepare.command")
    def test_chart_pair_and_limit(self):
        async def run():
            await asyncio.gather(self.exercise(False,5), self.exercise(True,2), self.exercise(False,0))
        asyncio.run(run())

    def test_solo_only_uses_free_tail(self):
        async def drive(seconds):
            api = Mock()
            api.run = AsyncMock()
            end = probe.now()+timedelta(seconds=seconds)
            ws = Wire(3)
            async def release(ws, approval, gen, log, window, trades, solo, snapshot):
                trades.clear()
                return True
            with patch("probe.check_switches", release), patch("probe.change", AsyncMock(return_value=3)), \
                    patch("probe.listen", AsyncMock()):
                result = await probe.session(ws, "test", [], 1, Mock(), (end-timedelta(minutes=10),end),
                                             True, True, AsyncMock(), api)
            self.assertEqual(result, "restore")
            if seconds >= 15:
                self.assertEqual(api.run.await_args.kwargs, {"pair":True, "deadline":end})
            else:
                api.run.assert_not_awaited()
        asyncio.run(drive(18))
        asyncio.run(drive(9))

    def test_monitor_runs_once_after_main_trial(self):
        async def drive():
            api = Mock(now=probe.now, listen=AsyncMock())
            win = j.Window(probe.now(), {}, api)
            ws, log = Mock(), Mock()
            with patch.object(j, "start_java") as start:
                await win.monitor(ws, "test", 1, log)
                await win.monitor(ws, "test", 2, log)
                start.assert_not_called()
            self.assertEqual([c.args[0] for c in log.call_args_list], ["java_start", "java_result"])
            self.assertEqual(log.call_args.kwargs["reason"], "no-rest-session")
        asyncio.run(drive())

    def test_partial_report_is_distinct_from_python(self):
        rows = [dict(event="start",day=DAY,symbols=[PRIMARY,"247540"],interval=10,check_java=True),
                dict(event="java_start",gen=3,pair=True,revision="abc"),
                dict(event="java_result",gen=3,pair=True,reason="deadline",phase="mute-book",
                     held={"book":5},rest={"KRX":1},passed=[])]
        path = Mock()
        path.open.return_value = StringIO("\n".join(json.dumps(dict(e,at="2026-12-28T10:09:55+09:00"))
                                                      for e in rows))
        result = probe.summarize(path)
        self.assertIn("KRX 축소",result)
        self.assertIn("전달 차단",result)
        self.assertNotIn("성공 표본",result)

    def test_invalid_release_never_sent(self):
        test = j.Trial(None,1,False)
        test.active.add(CHANNELS[0])
        with self.assertRaises(ValueError):
            test.wire(dict(symbol=PRIMARY, type="2", tr=CHANNELS[0]))
        with self.assertRaises(ValueError):
            test.wire(dict(symbol=PRIMARY, type="1", tr=probe.VI))
        self.assertIn("판정 보류", "\n".join(j.summary([])))
