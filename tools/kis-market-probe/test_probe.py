import asyncio
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import AsyncMock, patch

import probe as p
from report import summarize

DAY = "20261228"
PAIR = ["005930", "247540"]


def frame_data(symbol, end="000000"):
    return f"{DAY}^{symbol}^종목^1^{'Y' if end == '000000' else 'N'}^{end}^090010^1^100^100^0^0^0^1^N"


def market(symbol, code="112", expected=""):
    return f"{symbol}^N^^{code}^{expected}^^^55^N^N"


def ack(tr, key, ok=True):
    return json.dumps(dict(header=dict(tr_id=tr, tr_key=key), body=dict(
        rt_cd="0" if ok else "1", msg_cd="OPSP0000" if ok else "OPSP0008",
        output=dict(key="never-log-this"))))


def rest(symbol, end="090210"):
    return dict(bsop_date=DAY, mksc_shrn_iscd=symbol, vi_cls_code="N",
                cntg_vi_hour="090010", vi_cncl_hour=end, vi_kind_code="1")


class FakeSocket:
    def __init__(self, packets):
        self.packets, self.sent, self.pongs = iter(packets), [], []

    async def recv(self):
        return next(self.packets, None) or self.done()

    def done(self):
        raise ConnectionError()

    async def send(self, data):
        self.sent.append(json.loads(data)["body"]["input"])

    async def pong(self, data):
        self.pongs.append(data)


class ProbeTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.path = Path(folder.name)/"events.jsonl"
        self.log("08:20:00", "start", symbols=PAIR, interval=10, day=DAY)

    def log(self, clock, event, **kw):
        obj = dict(at="2026-12-28T"+clock+"+09:00", event=event, **kw)
        with self.path.open("a") as f:
            print(json.dumps(obj), file=f)

    def test_three_subscriptions_ping_batch_and_replay(self):
        ping = '{"header":{"tr_id":"PINGPONG"}}'
        packets = [ping, ack(p.VI, DAY), ack(p.MARKET, PAIR[0]), ack(p.MARKET, PAIR[1]),
                   f"0|{p.MARKET}|002|{market(PAIR[0])}^{market(PAIR[1])}",
                   f"0|{p.VI}|002|{frame_data('000660')}^{frame_data('005380')}",
                   f"0|{p.VI}|001|{frame_data('000660')}",
                   f"0|{p.VI}|001|{frame_data('000660','090210')}"]
        ws = FakeSocket(packets)
        def write(event, **kw):
            self.log("08:21:00" if event == "ack" else "09:02:12", event, **kw)
        with patch("probe.asyncio.sleep", new_callable=AsyncMock), self.assertRaises(ConnectionError):
            asyncio.run(p.session(ws, "fake-key", p.plan(DAY, PAIR), 1, write))
        self.assertEqual([(d["tr_id"], d["tr_key"]) for d in ws.sent],
                         [(p.VI, DAY), (p.MARKET, "005930"), (p.MARKET, "247540")])
        self.assertEqual(ws.pongs, [ping.encode()])
        self.assertNotIn("never-log-this", self.path.read_text())
        self.assertNotIn("fake-key", self.path.read_text())
        rows = p.rest_rows(dict(rt_cd="0", output=[rest("000660"), rest("005380")]))
        for stamp in ("09:02:13", "09:02:23"):
            self.log(stamp, "rest", rows=rows)
        self.log("09:03:00", "disconnect", gen=1)
        result = summarize(self.path)
        for text in ("다종목 수신 확인", "공통 관측 1/4", "중복 1건", "양쪽 관측 1쌍",
                     "발동 REST 표본 2건 / WS 일치 2건", "해제 REST 표본 2건 / WS 일치 1건"):
            self.assertIn(text, result)

    def test_ack_without_data_never_proves_coverage(self):
        self.log("08:25:00", "ack", gen=1, tr=p.VI, key=DAY, ok=True)
        self.log("09:03:00", "disconnect", gen=1)
        report = summarize(self.path)
        self.assertIn("다종목 범위 판정 보류", report)
        self.assertIn("REST 표본 없음", report)

    def test_exclude_gap_and_preexisting_rest_activations(self):
        self.log("08:25:00", "ack", gen=1, tr=p.VI, key=DAY, ok=True)
        self.log("09:00:05", "disconnect", gen=1)
        self.log("09:01:00", "ack", gen=2, tr=p.VI, key=DAY, ok=True)
        self.log("09:03:00", "rest", rows=p.rest_rows(dict(rt_cd="0", output=[rest("000660")])))
        result = summarize(self.path)
        self.assertIn("발동 REST 표본 0건", result)
        self.assertIn("해제 REST 표본 1건", result)
        self.assertIn("구간 밖 REST 1건", result)

    def test_wrong_key_rejection_and_malformed_payload(self):
        ws = FakeSocket([ack(p.VI,"005930"), ack(p.VI, DAY, False), "0|H0STVIC0|002|bad"])
        def log(event, **kw):
            self.log("09:00:00", event, **kw)
        for expected in [None, False, None]:
            self.assertIs(asyncio.run(p.receive(ws, (p.VI, DAY), 1, log)), expected)
        result = summarize(self.path)
        for text in ("날짜 키 승인 미확인", "unmatched ACK", "OPSP0008", "frame"):
            self.assertIn(text, result)

    def test_market_expected_code_and_vi_are_not_market_open(self):
        row = list(p.decode(f"0|{p.MARKET}|001|{market(PAIR[0],'','112')}^J"))[0][1]
        self.assertEqual((row["market"], row["expected"], row["exchange"]), ("","112","J"))
        self.assertRaises(ValueError, list, p.decode(f"0|{p.MARKET}|001|bad"))
        self.assertRaises(ValueError, p.rest_rows, dict(rt_cd="1", output=[]))

    def test_unknown_vi_status_counts_symbols_without_inventing_activations(self):
        self.log("08:25:00", "ack", gen=1, tr=p.VI, key=DAY, ok=True)
        for symbol in ["000660", "005380"]:
            self.log("09:00:11", "vi", gen=1, **p.vi_row(DAY, symbol, "?", "090010", "", "1"))
        result = summarize(self.path)
        self.assertIn("다종목 수신 확인", result)
        self.assertIn("발동 판독 0종목", result)
        self.assertIn("상태·시각 확인 필요", result)

    def test_full_offline_session_stops_and_logs_without_keys(self):
        from contextlib import asynccontextmanager, redirect_stdout
        import io

        class Socket(FakeSocket):
            async def recv(self):
                raw = next(self.packets, None)
                if raw:
                    return raw
                await asyncio.Future()

        @asynccontextmanager
        async def connect(*args, **kwargs):
            yield Socket([ack(tr, key) for tr, key in p.plan(DAY, PAIR)])

        async def finish(stop, log):
            for _ in range(300):
                if log.counts["rest"] and log.counts["ack"] == 3:
                    return
                await asyncio.sleep(0.01)
            self.fail("missing ACK or REST")

        path = self.path.parent / "full.jsonl"
        log = p.Journal(path)
        self.addCleanup(log.file.close)
        with patch("websockets.connect", connect), patch("probe.auth", return_value="secret-value"), \
             patch("probe.fetch_rest", return_value={"rt_cd": "0", "output": [rest("000660")]}), \
             patch("probe.monitor", finish), redirect_stdout(io.StringIO()):
            asyncio.run(p.run(["secret-value"]*2, p.datetime(2026,12,28,15,40,tzinfo=p.KST), PAIR, 10, log))
        log.file.close()
        self.assertEqual(log.counts["ack"], 3)
        self.assertEqual(log.counts["rest"], 1)
        self.assertEqual(log.counts["disconnect"], 1)
        self.assertNotIn("secret-value", path.read_text())
        self.assertNotIn("never-log-this", path.read_text())

    def test_rest_request_is_market_wide(self):
        self.assertEqual(p.params(DAY)["FID_INPUT_ISCD"], "")
        self.assertEqual(p.params(DAY)["FID_INPUT_DATE_1"], DAY)
        self.assertEqual(p.params(DAY)["FID_MRKT_CLS_CODE"], "0")


if __name__ == "__main__":
    unittest.main()
