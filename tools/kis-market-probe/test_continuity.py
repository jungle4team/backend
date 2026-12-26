import asyncio
from datetime import datetime, timedelta
from io import StringIO
import json
import unittest
from unittest.mock import AsyncMock, Mock, patch

import probe
from continuity import View, Observation, minute_report
from overlap import MARKETS
from test_overlap import tick, bar
from test_probe import DAY, PAIR, FakeSocket, ack
from test_trades import tick as wire
from trades import CHANNELS, BOOKS, PRIMARY, SECONDARY, KRX, NXT, UN


def sample():
    rows = {tr: [] for tr in CHANNELS}
    for tr in CHANNELS:
        for i, clock in enumerate(("100059", "100101", "100201", "100300")):
            count = 2 if tr == UN else 1
            for j in range(count):
                rows[tr].append(dict(tick(clock, 1, count*i+j+1, i*10+j), tr=tr))
    minutes = [dict(clock="100310", market=m,
                    bars={k: bar(2 if tr == UN else 1, 99) for k in ("1001", "1002")})
               for m, tr in MARKETS.items()]
    return {1: rows}, minutes


class ContinuityTests(unittest.TestCase):
    def test_full_and_limited_sessions(self):
        for solo in [False, True]:
            with self.subTest(solo=solo):
                start = datetime(2026, 12, 28, 10, tzinfo=probe.KST)
                clock = [start]
                stop = start+timedelta(minutes=10)
                active, events, books = set(), [], []
                capacity = 3 if solo else 8
                class Stop(Exception):
                    pass

                class Socket(FakeSocket):
                    async def send(sock, message):
                        await super().send(message)
                        tr, key = sock.sent[-1]["tr_id"], sock.sent[-1]["tr_key"]
                        pair = tr, key
                        if json.loads(message)["header"]["tr_type"] == "2":
                            active.remove(pair)
                            reply = ack(*pair).replace("OPSP0000","OPSP0001")
                        else:
                            self.assertNotIn(pair, active)
                            active.add(pair)
                            self.assertLessEqual(len(active), capacity)
                            if tr in BOOKS:
                                self.assertIn((KRX, SECONDARY), active)
                                self.assertIn((KRX, PRIMARY), active)
                                self.assertEqual(sum(t in BOOKS for t, s in active), 1)
                                if solo:
                                    self.assertGreaterEqual(clock[0],stop-timedelta(seconds=50))
                                books.append(tr)
                            reply = ack(*pair)
                        sock.packets = iter([reply])

                async def listen(ws, gen, log, until=None):
                    if until is None:
                        raise Stop()
                    clock[0] = max(clock[0], until)
                def log(event, **kw):
                    events.append((event, kw))

                base = probe.plan(DAY, PAIR)
                with patch("probe.now", side_effect=lambda: clock[0]), patch("probe.listen", listen), \
                     patch("probe.asyncio.sleep", new_callable=AsyncMock):
                    task = probe.session(Socket([]), "fake", base, 1, log, (start, stop), solo, True)
                    if solo:
                        self.assertEqual(asyncio.run(task), "restore")
                    else:
                        with self.assertRaises(Stop):
                            asyncio.run(task)
                        self.assertEqual(active, set(base))
                self.assertEqual(books[:4], list(BOOKS)+[next(iter(BOOKS))])
                self.assertEqual(clock[0], stop)

    def test_secondary_and_top_of_book(self):
        f = wire("100005",1).replace(PRIMARY,SECONDARY)
        self.assertEqual(next(probe.decode(f"0|{KRX}|001|"+f))[1]["symbol"],SECONDARY)
        for tr, width in zip(BOOKS, (63,62,66)):
            fields = ["0"]*width
            fields[0],fields[1],fields[3],fields[13] = PRIMARY,"100000","100","99"
            rows = list(probe.decode(f"0|{tr}|002|"+"^".join(fields*2)))
            self.assertEqual(len(rows), 2)
            self.assertEqual(rows[0][1]["bid"],99)
            self.assertEqual(rows[0][1]["ask"],100)
            with self.assertRaises(ValueError):
                list(probe.decode(f"0|{tr}|001|"+"^".join(fields[:22])))

    def test_book_only_after_ack_and_once(self):
        o = Observation()
        tr = next(iter(BOOKS))
        o.observe(dict(event="switch",tr=tr,gen=1,requested_ns=100),set(),DAY)
        book = dict(event="book",tr=tr,gen=1,symbol=PRIMARY,received_ns=110,bid=50,ask=51)
        live = {(1,tr,PRIMARY)}
        o.observe(book,set(),DAY)
        o.observe(dict(book,ask=0),live,DAY)
        o.observe(book,live,DAY)
        o.observe(book,live,DAY)
        self.assertEqual(o.latencies[tr],[10])
        self.assertEqual((o.late,o.invalid),(1,1))

    def test_no_venue_inference_even_when_duplicates_match(self):
        groups, samples = sample()
        out = "\n".join(minute_report(groups,samples))
        for s in ["동시 일치 2분","구분 불가 4건","통합 누락 후보 0건","분리 판정 보류","교체 {'일치': 3}"]:
            self.assertIn(s,out)
        for row in groups[1][UN]:
            row["extra"] = ["J"] if row["cumulative"] % 2 else ["NX"]
        self.assertIn("차집합 0건", "\n".join(minute_report(groups,samples)))
        groups[1][UN][3]["extra"] = ["J"]
        self.assertIn("차집합 2건", "\n".join(minute_report(groups,samples)))

    def test_disconnect_and_corrupt_minute_not_passed(self):
        groups, samples = sample()
        samples[0]["bars"]["1001"]["high"] = 300
        groups[1][NXT][2]["cumulative"] += 10
        out = "\n".join(minute_report(groups,samples))
        for s in ("OHLCV","누적량 불연속","판정 보류","공통 완전 분 없음"):
            self.assertIn(s,out)
        split = {g:{k:v[a:b] for k,v in groups[1].items()} for g,a,b in [(1,0,2),(2,2,None)]}
        self.assertIn("동시 일치 0분","\n".join(minute_report(split,samples)))

    def test_stale_same_market_after_roundtrip_and_inverse_ticks(self):
        v = View()
        first = v.select(1,(PRIMARY,KRX))
        v.select(2,(PRIMARY,KRX))
        v.select(2,(SECONDARY,KRX))
        self.assertEqual(v.refs[PRIMARY,KRX],1)
        v.select(1,(PRIMARY,NXT))
        v.select(1,(PRIMARY,KRX))
        self.assertFalse(v.accept(1,first))
        v.deliver(1,v.tabs[1],"latest")
        v.deliver(1,first,"stale")
        self.assertEqual(v.responses[1],"latest")
        for r in (tick("100101",2,3,1,101), tick("100101",1,1,2,100),
                  dict(tick("100101",3,3,3,200),symbol=SECONDARY)):
            v.update(r)
        self.assertEqual(v.snapshot(1)[2], (100,101,100,101,3))
        self.assertEqual(v.snapshot(2)[2][-2:], (200,3))

    def test_journal_replay_with_secondary_and_new_generation(self):
        groups, _ = sample()
        events = [dict(event="start",day=DAY,symbols=PAIR,interval=10,check_p0=True)]
        for tr,sym in [(k,PRIMARY) for k in CHANNELS]+[(KRX,SECONDARY)]:
            events.append(dict(event="ack",gen=1,tr=tr,key=sym,ok=True))
        for i in range(4):
            for tr in CHANNELS:
                for r in groups[1][tr]:
                    if r["received_ns"] // 10 == i:
                        events.append(dict(event="trade",gen=1,**r))
            events.append(dict(groups[1][KRX][i],gen=1,event="trade",symbol=SECONDARY,qty=7,
                               cumulative=7*(i+1),received_ns=i*10+2))
        events.append(dict(event="disconnect",gen=1))
        events.append(dict(events[-2],gen=2))
        path = Mock()
        path.open.return_value = StringIO("\n".join(json.dumps(dict(e,at="2026-12-28T10:00:01+09:00"))
                                                     for e in events))
        out = probe.summarize(path)
        for s in ("KRX 4건 / 필드","A KRX·NXT·통합 + B KRX 0.00초","요청 버전 오류 0건",
                  "미승인·해제 후 프레임 1건","전환 시 B 대조 3회"):
            self.assertIn(s,out)
        self.assertNotIn("체결 일자·종목·채널 불일치",out)

    def test_split_window_does_not_fake_concurrent_switches(self):
        o = Observation()
        live = {(1,k,PRIMARY) for k in CHANNELS}
        for i,k in enumerate(CHANNELS):
            o.observe(dict(tick("100101",1,1,i),gen=1,event="trade",tr=k),live,DAY)
        live = {(1,KRX,s) for s in (PRIMARY,SECONDARY)}
        for i in range(4):
            for s in (PRIMARY,SECONDARY):
                o.observe(dict(tick("100201",1,i+2,100+i),symbol=s,gen=1,event="trade"),live,DAY)
        out = "\n".join(o.report({},[]))
        self.assertIn("전환 시 B 대조 0회",out)
        self.assertIn("A KRX·NXT·통합 + B KRX 공통 시간 없음",out)

    def test_rejected_book_does_not_abort_trade_capture(self):
        now = datetime(2026,12,28,10,tzinfo=probe.KST)
        book = next(iter(BOOKS))
        ws = FakeSocket([ack(KRX,SECONDARY),ack(book,PRIMARY,ok=False)])
        trades = [(tr,PRIMARY) for tr in CHANNELS]
        log = Mock()
        with patch("probe.now", return_value=now):
            ok = asyncio.run(probe.check_switches(ws,"fake",1,log,(now,now+timedelta(minutes=10)),trades,False))
        self.assertTrue(ok)
        self.assertEqual(len(trades),4)
        log.assert_called_with("mode",gen=1,mode="book-unavailable")

    def test_corrupted_rest_cannot_repair_gap(self):
        groups, samples = sample()
        samples[0]["bars"]["1002"]["volume"] = 0
        self.assertIn("'미복구': 1","\n".join(minute_report(groups,samples)))
