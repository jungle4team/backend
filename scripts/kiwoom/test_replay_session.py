from io import BytesIO
import unittest
from zipfile import ZipFile
from rows import BASE, BOOK, TRADE
from replay_session import play


class SessionTest(unittest.TestCase):
    def archive(self, last=3):
        tape = BytesIO()
        with ZipFile(tape, "w") as z:
            root = "data/20261230/mock_sample/"
            z.writestr(root+"session.txt", f"last_seq={last}\nqueue_drops=0\nwrite_error=0")
            for name,fields,seq in [("ticks",TRADE,1),("orderbook",BOOK,3),("indices",["data"],2)]:
                values = [str(seq), str(2000000+seq*500000), "20261230", "005930", "095100"]+["1"]*len(fields)
                z.writestr(root+name+".csv", ",".join(BASE+fields)+"\n"+",".join(values)+"\n")
        return tape

    def test_clock_and_sequence(self):
        for speed in (1,10):
            times = []
            now = [0]
            def advance(seconds):
                now[0] += round(seconds*1e9)
            play(self.archive(), speed, lambda row: times.append((row[0],now[0])), clock=lambda:now[0],sleep=advance)
            self.assertEqual([("T",0),("I",500000000//speed),("B",1000000000//speed)],times)

    def test_reject_truncated_or_unknown_speed(self):
        with self.assertRaises(ValueError):
            play(self.archive(4),10,lambda row:None,sleep=lambda _:None)
        with self.assertRaises(ValueError):
            play(self.archive(),2,lambda row:None)
