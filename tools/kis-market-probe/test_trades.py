import asyncio
from contextlib import asynccontextmanager
import json
from io import StringIO
from unittest.mock import Mock
import unittest
from unittest.mock import AsyncMock, patch

import probe as p
from test_probe import FakeSocket, DAY, PAIR, ack
from trades import CHANNELS, KRX, NXT, UN, comparison
from collections import Counter


def tick(t, qty, extra=()):
    row = [""]*47
    row[0], row[1], row[2], row[12], row[13] = "005930", t, "80000", str(qty), "1000"
    row[33], row[46] = DAY, "2"
    return "^".join(row+list(extra))


def trade(tr, t, qty, ns=0):
    d = next(p.decode(f"0|{tr}|001|"+tick(t, qty)))[1]
    return dict(d, received_ns=ns)


class Trades(unittest.TestCase):
    def test_report_excludes_early_ticks_and_vi_gap(self):
        records = []
        def log(at, event, gen, **data):
            records.append(json.dumps(dict(at="2026-12-28T"+at+"+09:00", event=event, gen=gen, **data)))
        log("08:20:00", "start", 1, day=DAY, symbols=PAIR, interval=10, compare_trades=True)
        log("08:20:01", "ack", 1, tr=p.VI, key=DAY, ok=True)
        log("10:00:00", "mode", 1, mode="solo")
        log("10:00:00", "disconnect", 1)
        log("10:00:02", "trade", 2, **trade(KRX, "100002", 5))
        for tr in CHANNELS:
            log("10:00:03", "ack", 2, tr=tr, key="005930", ok=True)
        for t in ("100004","100005","100006"):
            for tr in CHANNELS:
                log("10:00:"+t[-2:], "trade", 2, **trade(tr, t, 1))
        log("10:00:08", "rest", 2, rows=[p.vi_row(DAY,"000660","Y","100005","000000","1")])
        log("10:10:00", "disconnect", 2)
        log("10:10:03", "ack", 3, tr=p.VI, key=DAY, ok=True)
        path = Mock()
        path.open.return_value = StringIO("\n".join(records))
        out = p.summarize(path)
        for s in ("구간 밖 REST 1건", "KRX 3건 / 필드 수별", "일치 1건 / 개별에만 1건"):
            self.assertIn(s, out)

    def test_batch_and_suffix(self):
        ws = FakeSocket(["0|H0UNCNT0|002|"+tick("100002", 1, ["J"])+"^"+tick("100002", 2, ["NX"])])
        rows = []
        asyncio.run(p.receive(ws, None, 1, lambda name, **d: rows.append(d)))
        self.assertEqual([r["extra"] for r in rows], [["J"], ["NX"]])
        self.assertEqual(rows[0]["received_ns"], rows[1]["received_ns"])
        self.assertEqual(rows[1]["qty"], 2)
        with self.assertRaises(ValueError):
            list(p.decode("0|H0UNCNT0|002|"+tick("100002", 3)))

    def test_matching_overlap_duplicates_and_latency(self):
        group = {tr: [trade(tr, "100000", 1), trade(tr, "100004", 1)] for tr in CHANNELS}
        group[KRX] += [trade(KRX, "100001", 5), trade(KRX, "100002", 4, 2000000)]
        group[NXT] += [trade(NXT, "100001", 5), trade(NXT, "100003", 2, 6000000)]
        group[UN] += [trade(UN, "100001", 5), trade(UN, "100002", 4, 5000000),
                      trade(UN, "100003", 2, 5000000), trade(UN, "100003", 9)]
        out = "\n".join(comparison({1:group}, set(), Counter()))
        for s in ["일치 3건 / 개별에만 1건 / 통합에만 1건", "KRX 수신 1건 / 중앙값 +3.000ms",
                  "NXT 수신 1건 / 중앙값 -1.000ms"]:
            self.assertIn(s, out)
        group[NXT] = []
        self.assertIn("판정 보류", "\n".join(comparison({1:group}, set(), Counter())))

    def drive(self, limited=False, reject=False, late=False):
        base = p.plan(DAY, PAIR)
        trades = [(tr, "005930") for tr in CHANNELS]
        initial = [ack(*x) for x in base]
        trade_acks = [ack(*x) for x in trades]
        start = p.datetime(2026,12,28,10,0,tzinfo=p.KST)
        end = start+p.timedelta(minutes=10)
        clock = [end if late else start]
        requests, events, active = [], [], []
        class Stop(Exception):
            pass
        class Socket(FakeSocket):
            async def send(self, data):
                await super().send(data)
                self.sent[-1]["type"] = json.loads(data)["header"]["tr_type"]
        @asynccontextmanager
        async def connect(*a, **kw):
            self.assertFalse(active)
            idx = len(requests)
            if idx > 2:
                self.fail("unexpected connection")
            if not idx and limited and not late:
                packets = initial+[ack(*trades[0], ok=False)]
            elif idx == 1 and limited:
                packets = [ack(*trades[0], ok=False)] if reject else trade_acks
            elif not limited and not late:
                packets = initial+trade_acks+[a.replace("OPSP0000","OPSP0001") for a in trade_acks]
            else:
                packets = initial
            ws = Socket(packets)
            requests.append(ws.sent)
            active.append(ws)
            try:
                yield ws
            finally:
                active.pop()
        async def listen(ws, gen, log, until=None):
            if until is None:
                raise Stop()
            clock[0] = until
        def log(event, **data):
            events.append((event, data))
        with patch("websockets.connect", connect), patch("probe.auth", return_value="fake"), \
             patch("probe.now", side_effect=lambda:clock[0]), patch("probe.listen", listen), \
             patch("probe.asyncio.sleep", new_callable=AsyncMock), self.assertRaises(Stop):
            asyncio.run(p.collect("k","s",DAY,PAIR,log,(start,end)))
        return [[(r["tr_id"],r["type"]) for r in group] for group in requests], events

    def test_cap_fallback_and_restoration(self):
        req, events = self.drive(limited=True)
        self.assertEqual(req[0][-1], (KRX,"1"))
        self.assertEqual(req[1], [(tr,"1") for tr in CHANNELS])
        self.assertEqual(req[2], [(p.VI,"1"),(p.MARKET,"1"),(p.MARKET,"1")])
        self.assertEqual(sum(e=="disconnect" for e,d in events), 3)

    def test_cap_again_restores_without_loop(self):
        req, _ = self.drive(limited=True, reject=True)
        self.assertEqual(len(req),3)
        self.assertEqual(req[-1][0], (p.VI,"1"))

    def test_six_on_one_connection_with_release(self):
        req, _ = self.drive()
        self.assertEqual(len(req),1)
        self.assertEqual(req[0][3:], [(tr,kind) for kind in ("1","2") for tr in CHANNELS])

    def test_late_start_skips_comparison(self):
        req, _ = self.drive(late=True)
        self.assertEqual([len(group) for group in req],[3])
