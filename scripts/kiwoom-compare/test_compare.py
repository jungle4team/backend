import json
from pathlib import Path
import tempfile
import unittest
from relay import Capture, SUFFIX, stream
from report import analyze


def row(venue, n, symbol, book=False, origin=None):
    count = 72 if book else 19
    cells = ["0"] * count
    cells[:6] = ["B" if book else "T", str(n), "1798592401000000", "20261230", symbol, "100001"]
    cells[-2] = symbol + SUFFIX[venue]
    if book:
        cells[6:10] = ["100", "4" if venue=="INTEGRATED" else "2", "99", "6" if venue=="INTEGRATED" else "3"]
        cells[-1] = ""
    else:
        cells[6:9] = ["-99","2","10"]
        cells[-1] = origin or venue
    return cells


class TestCompare(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.out = Path(tmp.name)
        self.root = self.out/"compare_1798592400000000"
        self.root.mkdir()
        self.codes = [f"{i:06d}" for i in range(1,11)]
        (self.root/"symbols.txt").write_text("\n".join(self.codes))
        self.capture = Capture(self.root)
        self.rows = {v:[] for v in SUFFIX}
        for v, rows in self.rows.items():
            for code in self.codes:
                for origin in (["KRX","NXT"] if v=="INTEGRATED" else [v]):
                    rows.append(row(v,len(rows)+1,code,origin=origin))
                rows.append(row(v,len(rows)+1,code,book=True))

    def write(self):
        with (self.root/"events.csv").open("w",encoding="ascii") as f:
            for v, rows in self.rows.items():
                for r in rows:
                    print(",".join([v,*r]),file=f)
        (self.root/"finish.txt").write_text(" ".join(str(len(items)) for items in self.rows.values()))

    def report(self, expected):
        self.write()
        self.assertEqual(expected,analyze(self.capture,self.out))
        return json.loads((self.out/"summary.json").read_text())["symbols"][self.codes[0]]

    def test_equal_price_and_quantity_are_two_occurrences(self):
        self.assertEqual(4,self.report("MATCH")["INTEGRATED_qty"])

    def test_missing_print(self):
        self.rows["INTEGRATED"].pop(1)
        for n,r in enumerate(self.rows["INTEGRATED"],1):
            r[1]=str(n)
        self.assertEqual(1,self.report("REVIEW")["missing_integrated"])

    def test_venue_disagreement(self):
        self.rows["INTEGRATED"][0][-1]="NXT"
        self.assertEqual(1,self.report("REVIEW")["venue_diff"])

    def test_unknown_execution_source_is_not_assumed(self):
        self.rows["INTEGRATED"][0][-1]=""
        self.assertEqual("INCONCLUSIVE",self.report("REVIEW")["status"])

    def test_book_skew(self):
        self.rows["KRX"][1][2]="1798592401800000"
        self.assertEqual(1,self.report("REVIEW")["book_skipped"])

    def test_book_market_price_merge(self):
        self.rows["NXT"][1][6]="101"
        self.rows["INTEGRATED"][2][7]="2"
        self.rows["INTEGRATED"][2][10:12]=["101","2"]
        self.report("MATCH")
        self.rows["INTEGRATED"][2][11]="3"
        self.assertEqual(1,self.report("REVIEW")["book_diff"])

    def test_wrong_callback_key(self):
        self.rows["KRX"][1][-2]+="_NX"
        self.write()
        with self.assertRaisesRegex(ValueError,"callback route"):
            list(self.capture.batches())

    def test_gap(self):
        self.rows["NXT"][1][1]="3"
        self.write()
        with self.assertRaisesRegex(ValueError,"gap"):
            list(self.capture.batches())

    def test_follow_does_not_forward_partial_rows(self):
        self.write()
        done=self.root/"finish.txt"
        done.unlink()
        path=self.root/"events.csv"
        data=path.read_bytes()
        path.write_bytes(data[:-2])
        stream=self.capture.batches(follow=True)
        self.assertEqual(29,len(next(stream)["INTEGRATED"]))
        with path.open("ab") as file:
            file.write(data[-2:])
        done.write_text("20 20 30")
        self.assertEqual("30",next(stream)["INTEGRATED"][0][1])
        self.assertEqual([],list(stream))

    def test_failed_collector_never_completes(self):
        self.write()
        (self.root/"failed.txt").write_text("incomplete")
        with self.assertRaisesRegex(ValueError,"reported failure"):
            list(self.capture.batches(follow=True))

    def test_incomplete_end(self):
        self.write()
        (self.root/"finish.txt").write_text("19 20 30")
        with self.assertRaisesRegex(ValueError,"counts"):
            list(self.capture.batches())

    def test_empty_leg(self):
        self.rows["NXT"].clear()
        self.assertEqual("MISSING",self.report("REVIEW")["status"])

    def test_wrong_summary(self):
        self.write()
        self.assertEqual("DB_DIFF",analyze(self.capture,self.out,{}))

    def test_independent_resume(self):
        self.write()
        class Fake:
            first = {}
            def send(self,msg):
                self.req=json.loads(msg)
            def recv(self,timeout):
                req=self.req
                body=dict(v=1,sessionUs=req["sessionUs"])
                if req["type"]=="HELLO":
                    body.update(ack=dict(KRX=20,NXT=6,INTEGRATED=0))
                elif req["type"]=="BATCH":
                    self.first[req["venue"]]=int(req["rows"][0][1])
                    body.update(venue=req["venue"],ack=int(req["rows"][-1][1]))
                else:
                    body.update(totals={})
                return json.dumps(body)
        ws=Fake()
        stream(ws,self.capture)
        self.assertEqual({"NXT":7,"INTEGRATED":1},ws.first)


if __name__=="__main__":
    unittest.main()
