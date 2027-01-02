"""Merge the collector's three append-only CSVs without reading partial writes."""

TRADE = "price_signed qty_signed cum_volume cum_value_raw best_ask_signed best_bid_signed change open_signed high_signed low_signed change_code".split()
BOOK = [f"{field}_{n}" for n in range(1, 11)
        for field in ("ask_price_signed", "ask_qty", "bid_price_signed", "bid_qty")]
BOOK += [f"{field}_{n}" for n in range(1, 11) for field in ("ask_qty_delta", "bid_qty_delta")]
BOOK += "ask_total ask_total_delta bid_total bid_total_delta".split()
BASE = "seq recv_us_utc date_kst symbol exchange_hhmmss".split()
FILES = {"ticks.csv": "T", "orderbook.csv": "B", "indices.csv": "I"}


class Input:
    def __init__(self, stream, kind, offset=0):
        self.file, self.kind = stream, kind
        header = stream.readline().decode("utf-8-sig").strip().split(",")
        expected = {"T": TRADE, "B": BOOK}.get(kind)
        if header[:5] != BASE or (expected and header[5:] != expected):
            raise ValueError(f"unexpected {kind} CSV header")
        self.width = len(header)
        self.offset = stream.tell()
        if offset:
            if offset < self.offset:
                raise ValueError("invalid offset")
            stream.seek(offset)
            self.offset = offset
        self.row = None

    def peek(self):
        if self.row is not None:
            return self.row
        raw = self.file.readline(8193)
        if len(raw) > 8192:
            raise ValueError("row exceeds bound")
        if not raw.endswith(b"\n"):
            if raw:
                self.file.seek(self.offset)
            return None
        if self.kind == "I":
            # Only the routing columns of an index are needed. Never send OCX sRealData.
            fields = raw.split(b",", 5)[:5]
            fields = [f.decode("ascii") for f in fields]
        else:
            fields = raw.rstrip(b"\r\n").decode("ascii").split(",")
            if len(fields) != self.width:
                raise ValueError(f"wrong {self.kind} field count")
        self.row = (int(fields[0]), [self.kind, *fields])
        return self.row

    def pop(self):
        self.offset = self.file.tell()
        row, self.row = self.row, None
        return row


class Merge:
    def __init__(self, streams, offsets=None):
        self.files = {name: Input(stream, FILES[name], (offsets or {}).get(name, 0))
                      for name, stream in streams.items()}

    def offsets(self):
        return {name: reader.offset for name, reader in self.files.items()}

    def next(self):
        best = None
        for reader in self.files.values():
            item = reader.peek()
            if item is not None and (best is None or item[0] < best.row[0]):
                best = reader
        return best
