import json
import tempfile
import time
import unittest
from pathlib import Path

from relay import pulse, stream
from rows import BASE, BOOK, TRADE, Input


class Receiver:
    def __init__(self):
        self.ack = 0
        self.frames = []
        self.drop_reply = False

    def send(self, wire):
        packet = json.loads(wire)
        self.frames.append(packet)
        for row in packet.get("rows", []):
            if int(row[1]) != self.ack + 1:
                raise AssertionError("non-contiguous or duplicated delivery")
            self.ack += 1

    def recv(self, timeout):
        if self.drop_reply and self.ack:
            self.drop_reply = False
            raise ConnectionError("lost reply after commit")
        return json.dumps({"v": 1, "type": "ACK", "ack": self.ack})


class RelayTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.session = Path(temp.name) / "mock_1798588305782199"
        self.checkpoint = Path(temp.name) / "cursor.json"
        self.session.mkdir()
        self.receiver = Receiver()
        self.csv("ticks", TRADE, [1, 3])
        self.csv("orderbook", BOOK, [2])
        self.csv("indices", ["other"], [4])
        self.finish(4)

    def csv(self, name, fields, seqs):
        with (self.session / (name + ".csv")).open("w") as f:
            print(",".join(BASE + fields), file=f)
            for seq in seqs:
                symbol = "001" if name == "indices" else "010140"
                print(f"{seq},1798592400000000,20261230,{symbol},100000," + ",".join(["1"]*len(fields)), file=f)

    def finish(self, seq):
        (self.session / "session.txt").write_text(f"last_seq={seq}\nqueue_drops=0\nwrite_error=0\n")

    def run_once(self, follow=False):
        return stream(self.receiver, self.session, self.checkpoint, follow)

    def test_merge_and_checkpoint(self):
        self.assertEqual(4, self.run_once())
        packet = self.receiver.frames[-1]
        self.assertEqual("BACKFILL", packet["type"])
        self.assertEqual(["T", "B", "T", "I"], [row[0] for row in packet["rows"]])
        self.assertEqual(6, len(packet["rows"][-1]))
        self.assertEqual(4, self.run_once())
        self.assertEqual("HELLO", self.receiver.frames[-1]["type"])
        self.receiver.ack = 0
        self.assertEqual(4, self.run_once())  # Server restored to an older snapshot.

    def test_lost_reply_resumes_from_database(self):
        self.csv("ticks", TRADE, [1, 3, *range(5, 519)])
        self.finish(518)
        self.receiver.drop_reply = True
        with self.assertRaises(ConnectionError):
            self.run_once()
        self.assertFalse(self.checkpoint.exists())
        self.assertEqual(518, self.run_once())
        self.assertEqual("513", self.receiver.frames[-1]["rows"][0][1])

    def test_missing_sequence_stops_before_ack(self):
        self.csv("orderbook", BOOK, [])
        with self.assertRaisesRegex(ValueError, "source seq 2"):
            self.run_once()
        self.assertEqual(0, self.receiver.ack)

    def test_partial_record_waits_for_newline(self):
        path = self.session / "ticks.csv"
        path.write_bytes(path.read_bytes().rstrip())
        with path.open("rb") as f:
            reader = Input(f, "T")
            reader.peek()
            reader.pop()
            self.assertIsNone(reader.peek())
            with path.open("ab") as writer:
                writer.write(b"\n")
            self.assertEqual(3, reader.peek()[0])

    def test_stale_collector_cannot_signal_live(self):
        path = self.session / "operation.csv"
        path.write_text("1,1,3\n")
        with self.assertRaises(ConnectionError):
            pulse(self.session)
        now = time.time_ns() // 1000
        path.write_text(f"{now},{now},3\n")
        self.assertEqual({"receivedUs": now, "code": "3"}, pulse(self.session))

    def test_only_new_rows_are_live(self):
        original = self.receiver.recv
        def append_after_ack(timeout):
            if self.receiver.ack == 4:
                with (self.session / "ticks.csv").open("a") as f:
                    print("5,1798592400000001,20261230,010140,100001," + ",".join(["1"]*len(TRADE)), file=f)
                self.finish(5)
            return original(timeout)
        self.receiver.recv = append_after_ack
        now = time.time_ns() // 1000
        (self.session / "operation.csv").write_text(f"{now},{now},3\n")
        self.assertEqual(5, self.run_once(True))
        self.assertEqual(["HELLO","BACKFILL","TAIL"], [f["type"] for f in self.receiver.frames])
        self.assertEqual("3", self.receiver.frames[-1]["operation"]["code"])
