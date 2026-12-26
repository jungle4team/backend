import asyncio
from collections import Counter
import csv
from datetime import timedelta
from pathlib import Path
from random import Random
import tempfile
import unittest
from unittest.mock import patch
from contextlib import redirect_stdout
from io import StringIO
import shlex

import freshness as f
import probe
from test_recovery import book, trade, START, KRX_BOOK
from trades import PRIMARY, KRX, NXT


class ThresholdTests(unittest.TestCase):
    def test_analytic_detection_matches_independent_millisecond_replay(self):
        rng = Random(1007)
        for _ in range(75):
            trades, books = [sorted({0, 100, *rng.sample(range(1, 100), rng.randrange(4, 32))})
                             for _ in range(2)]
            q = rng.choice([3, 5, 10])
            c = rng.choice([q, 15, 20])
            spans = f.indexes(list(f.timeline(trades, books)), q, c)
            def recent(t, b, clock):
                return clock-max(t, b) < q and clock-min(t, b) < c
            def last(rows, clock):
                return max(t for t in rows if t <= clock)
            frames = [(last(trades, ms), last(books, ms)) for ms in range(100)]
            clean = [recent(t, b, ms) for ms, (t, b) in enumerate(frames)]
            self.assertEqual(spans[0].total, sum(clean))
            for start in range(1, 95, 7):
                t, b = frames[start-1]
                if not recent(t, b, start):
                    continue
                for mode in f.MODES:
                    first = next((ms for ms in range(start, 100)
                                  if clean[ms] and not recent(t if mode != "book" else frames[ms][0],
                                                              b if mode != "trade" else frames[ms][1], ms)), 100)
                    self.assertEqual(first, f.detect(mode, t, b, q, c, spans, 100))

    def test_continuous_data_and_short_losses(self):
        stream = list(range(0, 60100, 100))
        cases = {(r["drop"], r["duration_ms"]): r for r in
                 f.evaluate([((PRIMARY,"open"), stream, stream)], [(500, 2000)])}
        self.assertEqual(cases["trade", 1000]["fn_pct"], 100)
        self.assertEqual(cases["trade", 1000]["p95_ms"], "")
        self.assertEqual(cases["trade", 3000]["p95_ms"], 1999)
        self.assertEqual(cases["book", 3000]["fn_pct"], 0)
        self.assertEqual(cases["both", 1000]["p50_ms"], 481)
        self.assertEqual(cases["both", 1000]["fp_proxy_pct"], 0)

    def test_sparse_control_and_no_loss_do_not_count_as_detections(self):
        stream = [0, 5500, 6500, 12000]
        rows = list(f.evaluate([((PRIMARY,"close"), stream, stream)], [(500, 1000)]))
        self.assertEqual(rows[0]["blocked_ms"], 10500)
        self.assertEqual(rows[0]["fp_proxy_pct"], 87.5)
        self.assertFalse(rows[0]["trials"])
        self.assertEqual(rows[0]["fn_pct"], "")
        self.assertTrue(any(r["excluded_preblocked"] for r in rows))
        self.assertTrue(all(r["fn_pct"] == "" for r in rows if r["duration_ms"] > 12000))


class CaptureTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.out = Path(folder.name)
        self.tape = probe.Tape(self.out/"demo.jsonl")
        self.log = probe.Journal(self.out/"events.jsonl", self.tape)
        self.trace = self.log.timing = self.tape.timing = f.Recorder(self.out/f.TRACE)
        self.addCleanup(self.log.file.close)
        self.addCleanup(self.tape.file.close)
        self.addCleanup(self.trace.close)

    def send(self, raw, ms, gen=1):
        self.tape.receive(raw, gen, START+timedelta(milliseconds=ms), self.trace.origin+ms*1000000, True)

    def pair(self, ms, volume, gen=1):
        self.send(trade(KRX, PRIMARY, "100000", volume), ms, gen)
        self.send(book(KRX_BOOK, "100000"), ms, gen)

    def test_csv_integration_uses_received_ms_and_preserves_demo(self):
        self.log.demo_only = True
        self.log.timing_only = True
        async def drive():
            for i in range(501):
                for raw in (book(KRX_BOOK,"100000"), trade(KRX, PRIMARY,"100000",i+1)):
                    with patch("probe.time.monotonic_ns", return_value=self.trace.origin+i*100000000+999999):
                        await probe.receive(None, None, 9, self.log, raw=raw)
        with patch("probe.now", return_value=START):
            asyncio.run(drive())
        self.trace.close()
        self.assertEqual(self.tape.path.stat().st_size, 0)
        self.assertIn("5000/10000", f.summarize(self.out))
        with (self.out/"freshness.csv").open() as inp:
            rows = list(csv.DictReader(inp))
        self.assertEqual(len(rows), 26*3*8)
        self.assertEqual(rows[0]["observed_ms"], "50000")
        self.assertEqual(rows[0]["symbol"], PRIMARY)
        self.assertEqual(rows[0]["period"], "regular")

    def test_resets_duplicates_and_missing_samples(self):
        self.send(trade(NXT, PRIMARY, "100000", 3), 0)
        self.pair(0, 10)
        self.pair(201, 10)
        self.pair(451, 12)
        self.pair(900, 13, 2)
        self.log.timing.boundary("demo_release", dict(gen=2, ok=True, tr=KRX_BOOK, key=PRIMARY))
        self.pair(1100, 14, 2)
        self.send(book(KRX_BOOK, "100000", False), 1200, 2)
        self.pair(1300, 15, 2)
        self.trace.close()
        issues = Counter()
        groups = list(f.segments(self.out/f.TRACE, issues))
        self.assertEqual([t for _, t, _ in groups], [[0], [451], [900], [1100], [1300]])
        self.assertEqual(issues, {"duplicate":1, "gap":1})
        self.assertIn("판정 보류", f.summarize(self.out))

    def test_extra_samples_reuse_existing_connection_and_never_overlap_java(self):
        clock = [START+timedelta(minutes=14)]
        sock = object()
        windows = []
        async def listen(ws, gen, log, until=None):
            self.assertIs(ws, sock)
            if until:
                clock[0] = until
        async def record(ws, approval, gen, log, until, pairs):
            self.assertIs(ws, sock)
            self.assertTrue(log.timing_only)
            self.assertEqual(len(pairs), 6)
            self.assertEqual({p[0] for p in pairs}, {KRX, KRX_BOOK})
            windows.append((clock[0].strftime("%H:%M"), until.strftime("%H:%M")))
            clock[0] = until
            return True
        with patch("probe.now", side_effect=lambda: clock[0]), patch("probe.listen", listen), \
                patch("probe.record_morning", record):
            asyncio.run(probe.sample_later(sock, "dummy", 9, self.log))
        self.assertEqual(windows, [("11:30", "11:45"), ("15:00", "15:19")])
        self.assertFalse(self.log.timing_only)

    def test_scheduled_command_produces_report_without_network(self):
        cmd = (Path(__file__).parent/"scheduled-20261228.command").read_text().splitlines()[-1]
        args = shlex.split(cmd[cmd.index("probe.py"):])
        self.assertIn("--check-freshness", args)
        async def run(keys, stop, symbols, interval, log, *flags):
            self.assertTrue(all(flags))
            self.assertEqual(stop.strftime("%H:%M"), "15:40")
            log("start", day=START.strftime("%Y%m%d"), symbols=symbols)
            for i in range(201):
                for raw in (book(KRX_BOOK, "100000"), trade(KRX, PRIMARY, "100000", i+1)):
                    log.demo.receive(raw, 2, START+timedelta(milliseconds=i*100),
                                     log.timing.origin+i*100000000)
        with patch("sys.argv", args), patch("probe.ROOT", self.out), patch("probe.now", return_value=START), \
                patch("probe.run", run), patch("probe.credentials", return_value=("dummy", "dummy")), \
                redirect_stdout(StringIO()), self.assertRaises(SystemExit) as exit:
            probe.main()
        self.assertEqual(exit.exception.code, 0)
        folder, = (self.out/"runs").iterdir()
        self.assertIn("26조합", (folder/"report.txt").read_text())
        self.assertTrue((folder/"freshness.csv").is_file())
        before = (folder/"freshness.csv").read_bytes()
        with patch("sys.argv", ["probe.py","--report",str(folder/"events.jsonl")]), redirect_stdout(StringIO()):
            probe.main()
        self.assertEqual(before, (folder/"freshness.csv").read_bytes())
