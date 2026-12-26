import asyncio
import csv
from datetime import datetime, timedelta
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from overlap import (KRX, MARKETS, TR_ID, analyze, fetch_minute, poll_minutes, snapshot)
from probe import KST
from report import summarize

DAY = "20261228"


def tick(clock, qty, total, ns, price=100):
    return dict(day=DAY, symbol="005930", tr=KRX, clock=clock, qty=qty, cumulative=total,
                turnover=total*100, price=price, received_ns=ns, width=47, phase="2", extra=[])


def bar(volume, total):
    return dict(open=100, high=100, low=100, close=100, volume=volume, turnover=total*100)


def payload():
    return dict(rt_cd="0", output1=dict(acml_vol="1110", acml_tr_pbmn="111000",
                                       stck_prpr="100", ignored="private"),
                output2=[dict(stck_bsop_date=DAY, stck_cntg_hour="100100", stck_prpr="100",
                              stck_oprc="100", stck_hgpr="100", stck_lwpr="100",
                              cntg_vol="110", acml_tr_pbmn="111000")])


class OverlapTest(unittest.TestCase):
    def setUp(self):
        self.rows = [tick("100059", 10, 1000, 1), tick("100101", 100, 1100, 10),
                     tick("100115", 5, 1105, 30), tick("100115", 5, 1110, 35),
                     tick("100115", 7, 1117, 40), tick("100153", 3, 1120, 60),
                     tick("100202", 8, 1128, 80)]
        self.streams = {1: {KRX:self.rows}}
        self.query = dict(day=DAY, clock="100115", finish="100115", market="J",
                          begin_ns=20, end_ns=45, **snapshot(payload(), DAY))
        self.final = dict(day=DAY, clock="101010", finish="101010", market="J",
                          bars={"1001":bar(120,1120)})

    def check(self, **change):
        return analyze(self.streams, [dict(self.query, **change), self.final])[0]

    def test_partial_overlap_and_same_second_duplicates(self):
        result = self.check()
        self.assertEqual(result["status"], "표본 일치")
        self.assertEqual((result["buffer_ticks"],result["buffer_qty"]), (3,17))
        self.assertEqual((result["overlap_ticks"],result["overlap_qty"]), (2,10))
        self.assertEqual((result["naive_volume"],result["joined_volume"]), (130,120))
        self.assertEqual((result["naive_error"],result["joined_error"]), (10,0))

    def test_no_overlap_and_late_delivery(self):
        self.assertEqual(self.check(begin_ns=36)["overlap_qty"], 0)
        r = self.check(end_ns=32)
        self.assertEqual((r["overlap_qty"], r["late_overlap_qty"]), (5,5))
        self.assertEqual(self.check(end_ns=25)["late_overlap_qty"], 10)

    def test_stale_or_inconsistent_rest(self):
        self.assertEqual(self.check(begin_ns=41)["status"], "요청 전 미반영 틱 존재")
        skew = self.check(cumulative=1105)
        self.assertEqual(skew["status"], "REST 요약과 분봉 기준 불일치")
        self.assertEqual((skew["bar_implied_cumulative"],skew["overlap_qty"]),(1110,10))
        self.assertFalse(skew["summary_matches"])
        self.assertEqual(self.check(turnover=110500)["status"], "REST 요약과 분봉 기준 불일치")
        self.assertIn("OHLCV", self.check(bars={"1001":dict(bar(110,1110), high=200)})["status"])
        self.assertIn("현재 분봉 없음", self.check(bars={"1000":bar(10,1000)})["status"])
        self.assertIn("분 전환", self.check(finish="100200")["status"])

    def test_require_independent_closed_bar(self):
        self.assertEqual(analyze(self.streams,[self.query])[0]["status"], "마감 후 REST 미확인")
        self.final["bars"]["1001"]["volume"] = 128
        self.assertIn("마감 분봉", self.check()["status"])

    def test_gap_and_disconnect(self):
        self.streams = {1:{KRX:self.rows[:3]}, 2:{KRX:self.rows[3:]}}
        self.assertIn("온전한 분 없음", self.check()["status"])
        self.streams = {1:{KRX:self.rows}}
        self.rows.pop(2)
        self.assertIn("불연속", self.check()["status"])

    def test_endpoint_and_sanitized_response(self):
        headers = {"tr_id":"FHPST01390000","authorization":"fake"}
        now = datetime(2026,12,28,10,1,15,tzinfo=KST)
        with patch("requests.get") as get:
            get.return_value.json.return_value = payload()
            for market in MARKETS:
                data = fetch_minute("https://example.invalid", headers, market, lambda:now)
                args = get.call_args.kwargs
                self.assertEqual(args["params"]["FID_COND_MRKT_DIV_CODE"],market)
                self.assertEqual(args["params"]["FID_INPUT_HOUR_1"],"100115")
                self.assertEqual(args["headers"]["tr_id"],TR_ID)
                self.assertNotIn("private",str(data))
                self.assertNotIn("fake",str(data))
        self.assertEqual(headers["tr_id"],"FHPST01390000")
        with self.assertRaises(ValueError):
            snapshot(payload(),"20261229")
        with self.assertRaises(ValueError):
            snapshot({"rt_cd":"1"},DAY)

    def test_poll_recovery_and_final_round(self):
        start = datetime(2026,12,28,10,0,tzinfo=KST)
        end = start+timedelta(minutes=10)
        clock = [start]
        seen, events = [], []
        async def sleep(seconds):
            clock[0]+=timedelta(seconds=seconds)
        def fetch(base, headers, market, now):
            seen.append((now(),market))
            if len(seen)==1:
                raise TimeoutError()
            return {}
        with patch("overlap.asyncio.sleep",sleep), patch("overlap.fetch_minute",fetch):
            asyncio.run(poll_minutes("",{},(start,end),lambda:clock[0],
                                     lambda event,**k:events.append(event)))
        self.assertEqual(events[:2],["error","minute"])
        self.assertEqual({m for at,m in seen if at>=end},set(MARKETS))
        self.assertGreaterEqual(seen[0][0],start+timedelta(minutes=1))
        self.assertLess(seen[-1][0],end+timedelta(seconds=30))

    def test_offline_report_all_markets_and_csv(self):
        events = []
        def add(event, **kw):
            events.append(json.dumps(dict(at="2026-12-28T10:01:15+09:00",gen=1,event=event,**kw)))
        add("start", day=DAY, symbols=["005930","247540"],interval=10,check_overlap=True)
        for tr in MARKETS.values():
            add("ack",tr=tr,key="005930",ok=True)
        for market,tr in MARKETS.items():
            for r in self.rows:
                add("trade",**dict(r,tr=tr))
            add("minute",**dict(self.query,market=market))
            add("minute",**dict(self.final,market=market))
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder)/"events.jsonl"
            detail = Path(folder)/"overlap.csv"
            path.write_text("\n".join(events))
            report = summarize(path,detail)
            self.assertEqual(report.count("마감까지 일치 1회"),3)
            self.assertIn("단순 +10주 / 중복 제외 +0주",report)
            self.assertEqual(summarize(path),report)
            with detail.open(encoding="utf-8-sig") as f:
                rows = list(csv.DictReader(f))
            self.assertEqual([r["market"] for r in rows],list(MARKETS))
            self.assertTrue(all(r["joined_error"]=="0" for r in rows))
