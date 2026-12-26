"""Offline demo tape. Only allowlisted public quote columns, never ACKs or credentials."""
from collections import Counter
from datetime import datetime, timedelta, timezone
import json
from pathlib import Path
import re

from trades import BOOKS, BOOK_WIDTHS, CHANNELS, KRX, NXT, UN, PRIMARY, SECONDARY

KST = timezone(timedelta(hours=9))
THIRD = "247540"
SYMBOLS = (PRIMARY, SECONDARY, THIRD)
VENUES = {KRX: "KRX", NXT: "NXT", UN: "INTEGRATED"}
# Fill the small-capacity case first. Do not take any of the three monitoring slots.
DEMO_PLAN = [(KRX, PRIMARY), ("H0STASP0", PRIMARY), (KRX, SECONDARY),
             (NXT, PRIMARY), (UN, PRIMARY), ("H0STASP0", SECONDARY),
             (KRX, THIRD), ("H0STASP0", THIRD), ("H0NXASP0", PRIMARY), ("H0UNASP0", PRIMARY)]
TIME = re.compile(r"(?:[01][0-9]|2[0-3])[0-5][0-9][0-5][0-9]")
NUM = re.compile(r"[0-9]{1,18}")
CODE = re.compile(r"[A-Z0-9]{0,3}")
BOOK_COLUMNS = (*range(3, 45), 53)
TRADE_COLUMNS = (2, 12, 13)
# Preserve the ordinal layout consumed by KisQuote. Unknown fields remain blank.
def public_fields(tr, fields):
    book = tr in BOOKS
    out = [""] * (63 if book else 47)
    if fields[0] not in SYMBOLS or not TIME.fullmatch(fields[1]):
        raise ValueError("identity")
    out[:2] = fields[:2]
    for i in BOOK_COLUMNS if book else TRADE_COLUMNS:
        if not NUM.fullmatch(fields[i]):
            raise ValueError("numeric")
        out[i] = fields[i]
    if not book and (int(out[2]) == 0 or not 0 < int(out[12]) <= int(out[13])):
        raise ValueError("trade")
    for i in ((47, 48) if book else (7, 8, 9, 14, 45)):
        if NUM.fullmatch(fields[i]):
            out[i] = fields[i]
    for i in ((2, 62) if book else (3, 34, 35, 43, 46)):
        if i < len(fields) and CODE.fullmatch(fields[i]):
            out[i] = fields[i]
    if not book:
        if not re.fullmatch(r"[0-9]{8}", fields[33]):
            raise ValueError("day")
        out[33] = fields[33]
        if re.fullmatch(r"-?[0-9]{1,12}", fields[4]):
            out[4] = fields[4]
    return out


class Tape:
    def __init__(self, path):
        self.path = path
        self.file = path.open("x", encoding="utf-8", buffering=65536)
        self.counts = Counter()
        self.last = None
        self.failed = False
        self.timing = None

    def receive(self, raw, gen, at, received_ns=None, timing_only=False):
        if self.failed or not raw.startswith("0|"):
            return
        try:
            flag, tr, count, body = raw.split("|", 3)
            if tr not in VENUES and tr not in BOOKS:
                return
            n = int(count)
            if not 1 <= n <= 1000:
                raise ValueError("count")
            fields = body.split("^")
            widths = (BOOK_WIDTHS.get(tr)
                      or tuple(range(46, 65)))
            if fields[-1] == "" and (len(fields) % n or len(fields)//n not in widths
                                     or (tr in VENUES and len(fields) == 47*n+1)):
                fields.pop()
            width, rem = divmod(len(fields), n)
            if rem or width not in widths:
                raise ValueError("width")
            for offset in range(0, len(fields), width):
                try:
                    self.write(tr, [s.strip() for s in fields[offset:offset+width]], gen, at,
                               received_ns, timing_only)
                except ValueError:
                    self.counts["invalid_row"] += 1
        except (ValueError, IndexError):
            self.counts["invalid_frame"] += 1
        except OSError:
            self.failed = True
            print("시연용 녹화 쓰기 오류. 검증은 계속합니다.", flush=True)

    def write(self, tr, fields, gen, at, received_ns=None, timing_only=False):
        row = public_fields(tr, fields)
        kind = "book" if tr in BOOKS else "trade"
        if kind == "trade" and row[33] != at.strftime("%Y%m%d"):
            raise ValueError("wrong day")
        venue = VENUES[BOOKS.get(tr, tr)]
        if self.timing and venue == "KRX" and received_ns is not None:
            self.timing.quote(at, received_ns, gen, kind, row)
        if timing_only:
            return
        at = max(at, self.last) if self.last else at
        data = dict(at=at.isoformat(timespec="microseconds"), gen=gen, venue=venue,
                    type=kind, fields=row)
        self.file.write(json.dumps(data, separators=(",", ":"))+"\n")
        self.counts[f"{row[0]} {venue} {kind}"] += 1
        if self.last is None or self.last.second != at.second:
            self.file.flush()
        self.last = at

    def close(self):
        try:
            self.file.close()
        except OSError:
            self.failed = True
        print("시연용 녹화", self.path, dict(self.counts), "쓰기 오류" if self.failed else "", flush=True)


def convert_legacy(source, destination):
    """Local 12/24 file uses elapsed seconds. Anchor at its first exchange timestamp."""
    tape = Tape(destination)
    origin = None
    try:
        with source.open(encoding="utf-8") as records:
            for line in records:
                event = json.loads(line)
                data = event["data"]
                fields = list(data.values())
                elapsed = timedelta(seconds=event["at"])
                if origin is None:
                    origin = datetime.strptime(data["bsop_date"]+data["stck_cntg_hour"],
                                               "%Y%m%d%H%M%S").replace(tzinfo=KST) - elapsed
                tr = {"trade": KRX, "orderbook": "H0STASP0"}[event["type"]]
                stamp = (origin+elapsed).replace(hour=int(fields[1][:2]), minute=int(fields[1][2:4]),
                                                second=int(fields[1][4:]), microsecond=0)
                tape.write(tr, fields, 1, max(origin+elapsed, stamp))
    finally:
        tape.close()


if __name__ == "__main__":
    import argparse
    parser = argparse.ArgumentParser(description=convert_legacy.__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("destination", type=Path)
    args = parser.parse_args()
    convert_legacy(args.source, args.destination)
