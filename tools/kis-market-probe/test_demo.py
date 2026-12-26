import asyncio
from contextlib import redirect_stdout
from datetime import datetime, timedelta
from io import StringIO
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import AsyncMock, patch

import probe as p
from demo import Tape, DEMO_PLAN, THIRD
from test_probe import DAY, PAIR, FakeSocket, ack, frame_data
from test_trades import tick
from trades import CHANNELS, KRX, PRIMARY, SECONDARY


class DemoTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.out = Path(folder.name)
        self.tape = Tape(self.out/"demo.jsonl")
        self.log = p.Journal(self.out/"events.jsonl", self.tape)
        self.addCleanup(self.log.file.close)
        self.addCleanup(self.tape.file.close)
        self.at = datetime(2026, 12, 28, 9, 0, tzinfo=p.KST)

    def rows(self):
        self.tape.file.flush()
        return [json.loads(line) for line in self.tape.path.read_text().splitlines()]

    def test_only_public_columns_and_full_depth_are_recorded(self):
        row = tick("090000", 1).split("^")
        row[22] = "never-log-this"
        row[34], row[35], row[43] = "20", "N", "0"
        other = row.copy()
        other[0] = THIRD
        book = ["0"]*63
        book[0], book[1], book[12], book[42], book[62] = SECONDARY, "090000", "100", "150", "2"
        self.log.demo_only = True
        packets = ["0|H0STCNT0|002|"+"^".join(row+other), "0|H0STASP0|001|"+"^".join(book),
                   f"0|{p.VI}|001|"+frame_data(PRIMARY)]
        with patch("probe.now", return_value=self.at):
            ws = FakeSocket(packets)
            for _ in packets:
                asyncio.run(p.receive(ws, None, 7, self.log))
        rows = self.rows()
        self.assertEqual(len(rows), 3)
        self.assertEqual([r["fields"][0] for r in rows], [PRIMARY, THIRD, SECONDARY])
        self.assertEqual(rows[2]["fields"][12], "100")
        self.assertEqual(rows[2]["fields"][42], "150")
        self.assertEqual(rows[0]["fields"][35], "N")
        self.assertNotIn("never-log-this", self.tape.path.read_text())
        self.assertEqual(self.log.counts, {"vi": 1})

    def test_normal_comparison_also_produces_tape_without_mixing_channels(self):
        with patch("probe.now", return_value=self.at):
            for tr in CHANNELS:
                ws = FakeSocket([f"0|{tr}|001|"+tick("090000", 1)])
                asyncio.run(p.receive(ws, None, 1, self.log))
        self.assertEqual([r["venue"] for r in self.rows()], ["KRX", "NXT", "INTEGRATED"])
        self.assertEqual(self.log.counts["trade"], 3)

    def test_reject_other_day_malformed_and_non_quote_inputs(self):
        for raw in [ack(KRX, PRIMARY), "1|H0STCNT0|001|encrypted", "0|H0STCNT0|001|bad",
                    "0|H0STCNT0|001|"+tick("090000", 1).replace(DAY,"20261224")]:
            self.tape.receive(raw, 1, self.at)
        self.assertFalse(self.rows())
        self.assertEqual(self.tape.counts["invalid_frame"], 1)
        self.assertEqual(self.tape.counts["invalid_row"], 1)

    def drive(self, capacity, release_failure=False):
        now = [self.at]
        window = self.at+timedelta(hours=1), self.at+timedelta(hours=1, minutes=10)
        base = set(p.plan(DAY, PAIR))
        active, morning = set(), []
        class Done(Exception):
            pass

        class Socket(FakeSocket):
            async def send(sock, raw):
                await super().send(raw)
                pair = sock.sent[-1]["tr_id"], sock.sent[-1]["tr_key"]
                if now[0] >= window[0]:
                    self.assertEqual(active, base)
                    self.assertEqual(pair, (KRX, PRIMARY))
                    raise Done()
                if json.loads(raw)["header"]["tr_type"] == "2":
                    self.assertNotIn(pair, base)
                    if not release_failure:
                        active.remove(pair)
                    reply = ack(*pair, ok=not release_failure).replace("OPSP0000", "OPSP0001")
                else:
                    self.assertNotIn(pair, active)
                    ok = len(active) < capacity
                    if ok:
                        active.add(pair)
                        if pair not in base:
                            morning.append(pair)
                    reply = ack(*pair, ok=ok)
                sock.packets = iter([reply])

        async def listen(ws, gen, log, until=None):
            self.assertTrue(base.issubset(active))
            now[0] = until

        with patch("probe.now", side_effect=lambda: now[0]), patch("probe.listen", listen), \
                patch("probe.asyncio.sleep", new_callable=AsyncMock), redirect_stdout(StringIO()):
            work = p.session(Socket([]), "secret", p.plan(DAY, PAIR), 1, self.log, window, False, True)
            if release_failure:
                self.assertEqual(asyncio.run(work), "reconnect")
            else:
                with self.assertRaises(Done):
                    asyncio.run(work)
        self.assertFalse(self.log.demo_only)
        self.assertEqual(self.log.counts["ack"], 3)
        self.assertNotIn("secret", (self.out/"events.jsonl").read_text())
        self.assertEqual(morning, DEMO_PLAN[:capacity-3])

    def test_three_slots_keep_monitoring(self):
        self.drive(3)

    def test_partial_capacity_releases_only_accepted_demo_pairs(self):
        self.drive(6)

    def test_all_spare_slots_released_before_p0(self):
        self.drive(41)

    def test_release_failure_requests_clean_reconnect(self):
        self.drive(5, release_failure=True)
