import asyncio
from collections import Counter
from datetime import datetime, timedelta
from io import StringIO
import json
from unittest import TestCase
from unittest.mock import Mock, patch

import probe
from recovery import KRX_BOOK, checkpoint, fresh, join, results
from test_probe import DAY, PAIR, FakeSocket, ack
from test_trades import tick
from trades import BOOKS, CHANNELS, KRX, PRIMARY, SECONDARY


START = datetime(2026, 12, 28, 10, tzinfo=probe.KST)
END = START + timedelta(minutes=10)
BOOK_NX, BOOK_UN = tuple(BOOKS)[1:]


def book(tr, stamp, valid=True):
    row = ["0"] * {KRX_BOOK: 63, BOOK_NX: 65, BOOK_UN: 66}[tr]
    row[0], row[1], row[3], row[13] = PRIMARY, stamp, "101", "100"
    row[23], row[33] = "10" if valid else "0", "20"
    if tr == KRX_BOOK:
        row[62] = "2"
    return f"0|{tr}|001|" + "^".join(row)


def trade(tr, symbol, stamp, volume):
    row = tick(stamp, 1).split("^")
    row[0], row[13], row[34], row[35], row[43] = symbol, str(volume), "20", "N", "0"
    return f"0|{tr}|001|" + "^".join(row)


class Trials(TestCase):
    def drive(self, cap=9, invalid=False, rest_error=False, missing=None, release_error=False):
        clock = [START]
        base = set(probe.plan(DAY, PAIR)) if cap > 3 else set()
        trades = [(tr, PRIMARY) for tr in CHANNELS]
        active = base | set(trades)
        volume = Counter()
        log = [dict(event="start", at=START.isoformat(), day=DAY, symbols=PAIR, interval=10,
                    check_p0=True, check_recovery=True)]
        def record(event, **row):
            log.append(dict(event=event, at=clock[0].isoformat(), **row))
        for tr, symbol in trades:
            record("ack", tr=tr, gen=1, key=symbol, ok=True)
        calls = []

        class Socket(FakeSocket):
            async def send(sock, raw):
                await super().send(raw)
                pair = tr, symbol = tuple(sock.sent[-1].values())
                release = json.loads(raw)["header"]["tr_type"] == "2"
                packets = []
                if release:
                    self.assertIn(pair, active)
                    ok = not (release_error and tr == KRX_BOOK)
                    if ok:
                        active.remove(pair)
                    reply = ack(*pair, ok=ok).replace("OPSP0000", "OPSP0001")
                else:
                    self.assertNotIn(pair, active)
                    ok = len(active) < cap
                    if ok:
                        active.add(pair)
                    if tr in BOOKS:  # A stale frame before ACK is never evidence.
                        packets.append(book(tr, clock[0].strftime("%H%M%S")))
                    reply = ack(*pair, ok=ok)
                calls.append((clock[0], tr, symbol, release, ok, set(active)))
                sock.packets = iter(packets + [reply])

        async def drain(ws, gen, sink, until=None, ready=None):
            while clock[0] < until:
                if ready and ready():
                    break
                clock[0] = min(until, clock[0]+timedelta(seconds=0.5))
                stamp = clock[0].strftime("%H%M%S")
                for pair in sorted(active-base):
                    tr, sym = pair
                    if tr in BOOKS:
                        if missing == "book" and (KRX, PRIMARY) not in active:
                            continue
                        packet = book(tr, stamp, not (invalid and tr == BOOK_NX))
                    else:
                        if tr == KRX and sym == PRIMARY and missing == "trade" and (KRX_BOOK, PRIMARY) not in active:
                            continue
                        volume[pair] += 1
                        packet = trade(tr, sym, stamp, volume[pair])
                    ws.packets = iter([packet])
                    await probe.receive(ws, None, gen, sink)
                await asyncio.sleep(0)
        async def snapshot():
            if rest_error:
                raise ValueError("no snapshot")
            return volume[KRX, PRIMARY]
        ws = Socket([])
        with patch("probe.now", side_effect=lambda: clock[0]), patch("probe.listen", drain):
            ok = asyncio.run(probe.check_switches(ws, "private", 1, record, (START, END),
                                                  trades, cap == 3, snapshot))
        if ok:
            self.assertEqual(active, base | set(trades))
        self.assertLessEqual(max(len(c[-1]) for c in calls), cap)
        path = Mock()
        path.open.return_value = StringIO("\n".join(map(json.dumps, log)))
        report = probe.summarize(path)
        self.assertNotIn("private", str(log))
        return log, calls, report, ok

    def test_parallel_and_fallback(self):
        for cap in (9, 8, 3):
            with self.subTest(cap=cap):
                log, calls, report, ok = self.drive(cap)
                self.assertTrue(ok)
                for k in ("호가 복구", "체결 복구"):
                    self.assertIn(k+" · 성공 표본 있음", report)
                verdict = "성공 표본 있음" if cap > 3 else "판정 보류"
                self.assertIn("3시장 체결 유지 및 호가 왕복 · "+verdict, report)
                self.assertTrue(any(r["event"] == "volume_fence" and r["buffered"] for r in log))
                self.assertFalse(any(r["event"] == "trade" and r["at"] > END.isoformat() for r in log))
                first = next(i for i,r in enumerate(log) if r["event"] == "book_ready" and r["tr"] == BOOK_NX)
                released = next(i for i,r in enumerate(log) if r["event"] == "release" and r["tr"] == KRX_BOOK)
                self.assertLess(first, released)
                self.assertTrue(any((KRX_BOOK, PRIMARY) in active and (BOOK_NX, PRIMARY) in active
                                    for *_, active in calls))
                if cap > 3:
                    self.assertFalse(any(t < END and tr in CHANNELS and s == PRIMARY
                                         for t,tr,s,_,_,_ in calls))
                else:
                    self.assertTrue(all(t < END for t,*_ in calls))
                if cap == 8:
                    self.assertTrue(any(r["event"] == "channel_limit" for r in log))

    def test_release_failure_aborts_without_success(self):
        log, _, report, ok = self.drive(3, release_error=True)
        self.assertFalse(ok)
        self.assertEqual(log[-1]["event"], "channel_abort")
        self.assertIn("미완료 실험", report)
        self.assertNotIn("성공 표본 있음", report)

    def test_bad_candidate_never_drops_original(self):
        log, calls, report, ok = self.drive(invalid=True)
        self.assertTrue(ok)
        self.assertIn("유효 호가 미수신", report)
        self.assertIn("호가 왕복 · 판정 보류", report)
        self.assertFalse(any(r["event"] == "book_ready" and r["tr"] == BOOK_NX for r in log))
        first_drop = next(c for c in calls if c[1] in BOOKS and c[3])
        self.assertEqual(first_drop[1], BOOK_NX)
        self.assertIn((KRX_BOOK, PRIMARY), first_drop[-1])

    def test_bad_rest_or_absent_peer_does_not_pass(self):
        for kwargs, kind in [({"rest_error": True}, "체결"), ({"missing": "book"}, "체결"),
                             ({"missing": "trade"}, "호가")]:
            with self.subTest(kind=kind, kwargs=kwargs):
                _, _, report, ok = self.drive(3, **kwargs)
                self.assertTrue(ok)
                self.assertIn("KRX "+kind+" 복구 · 판정 보류", report)

    def test_volume_fence_requires_post_response_trade(self):
        rows = [dict(cumulative=v, qty=1) for v in range(10,14)]
        self.assertEqual(join(10, rows[:2], rows[2:]), ("ok", 1))
        self.assertEqual(join(10, rows[:2], []), ("no-live-tick", 1))
        self.assertEqual(join(10, [], rows[2:]), ("volume-gap", 0))
        self.assertEqual(join(10, rows[2:], rows[1:]), ("volume-gap", 0))

    def test_book_age_and_quantity(self):
        for tr in BOOKS:
            row = next(probe.decode(book(tr, "100000")))[1]
            self.assertTrue(fresh(row, START))
            for delta in (-1, 10):
                self.assertFalse(fresh(row, START+timedelta(seconds=delta)))
            for patch_row in [dict(ask_qty=0), dict(bid_qty=0), dict(ask=100), dict(regular=False)]:
                self.assertFalse(fresh(dict(row, **patch_row), START))

    def test_checkpoint_is_krx_only_and_validated(self):
        row = dict(stck_shrn_iscd=PRIMARY, temp_stop_yn="N", stck_prpr="100", acml_vol="42")
        with patch("requests.get") as get:
            get.return_value.json.return_value = dict(rt_cd="0", output=row)
            self.assertEqual(checkpoint("https://example.invalid", {}, DAY), 42)
            self.assertEqual(get.call_args.kwargs["params"]["FID_COND_MRKT_DIV_CODE"], "J")
            self.assertEqual(get.call_args.kwargs["headers"]["tr_id"], "FHKST01010100")
            for change in [dict(temp_stop_yn="Y"), dict(stck_bsop_date="20261225"), dict(stck_shrn_iscd=SECONDARY)]:
                get.return_value.json.return_value = dict(rt_cd="0", output=dict(row, **change))
                with self.assertRaises(ValueError):
                    checkpoint("https://example.invalid", {}, DAY)

    def test_late_book_and_ack_timeout(self):
        from recovery import Trial, Uncertain
        now = START+timedelta(seconds=4)
        async def change(sink, pair, release):
            sink("timeout", tr=pair[0], key=pair[1])
            return False
        trial = Trial(1, Mock(), lambda: now, change, None, None, True)
        trial.limit = END
        trial("ack", ok=True, tr=KRX_BOOK, key=PRIMARY)
        trial("book", **next(probe.decode(book(KRX_BOOK, "100003")))[1])
        self.assertFalse(trial.rows[KRX_BOOK])
        trial("book", **next(probe.decode(book(KRX_BOOK, "100004")))[1])
        self.assertEqual(len(trial.rows[KRX_BOOK]), 1)
        with self.assertRaises(Uncertain):
            asyncio.run(trial.request(BOOK_NX))

    def test_interrupted_evidence(self):
        report = "\n".join(results([dict(event="channel_pause", gen=1, full=True)]))
        self.assertIn("미완료", report)
        self.assertNotIn("성공 표본", report)
