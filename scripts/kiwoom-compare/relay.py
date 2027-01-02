"""Read-only replay or follow for the three-venue comparison receiver."""
import argparse
import datetime as dt
import json
import os
from pathlib import Path
import re
import ssl
import time
from urllib.parse import urlsplit

SUFFIX = {"KRX": "", "NXT": "_NX", "INTEGRATED": "_AL"}
KST = dt.timezone(dt.timedelta(hours=9))
PATH = "/internal/kiwoom/compare/v1"
NUMBER = re.compile(r"[+-]?[0-9]{1,17}")


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


class Capture:
    def __init__(self, folder):
        self.folder = Path(folder)
        require(re.fullmatch("compare_[0-9]{16}", self.folder.name), "invalid capture name")
        self.us = int(self.folder.name.split("_")[1])
        self.date = dt.datetime.fromtimestamp(self.us // 1000000, KST).strftime("%Y%m%d")
        self.codes = (self.folder / "symbols.txt").read_text(encoding="ascii").split()
        require(len(set(self.codes)) == len(self.codes) == 10 and
                all(re.fullmatch("[0-9]{6}", c) for c in self.codes), "expected 10 distinct codes")

    def parse(self, line, seq):
        parts = line.decode("ascii").rstrip("\r\n").split(",")
        venue, row = parts[0], parts[1:]
        require(venue in SUFFIX and row and len(row) == {"T": 19, "B": 72}.get(row[0]), "row shape")
        kind, n, stamp, day, symbol, clock = row[:6]
        require(n == str(seq[venue]+1) and symbol in self.codes and day == self.date, "gap, code or day")
        require(re.fullmatch("[0-9]{16}", stamp) and self.us <= int(stamp) and
                dt.datetime.fromtimestamp(int(stamp)//1000000, KST).strftime("%Y%m%d") == day, "receipt time")
        require(re.fullmatch("[0-9]{2}[0-5][0-9][0-5][0-9]", clock) and
                ("090000" <= clock < "153100" if venue == "KRX" else "080000" <= clock < "200100"), "exchange time")
        key = symbol + SUFFIX[venue]
        require(row[-2] in (key, "A"+key, "Q"+key), "callback route mismatch")
        require(re.fullmatch("[0-9A-Za-z_-]{0,16}", row[-1]) and (kind == "T" or not row[-1]), "FID 9081")
        require(all(not f or NUMBER.fullmatch(f) for f in row[6:-2]), "numeric field")
        if kind == "T":
            require(int(row[6]) and int(row[7]) and int(row[8] or 0) >= 0, "price, quantity or volume")
        else:
            require(all(int(row[i] or 0) >= 0 for i in (*range(7,46,2),66,68)), "book quantity")
        seq[venue] += 1
        return venue, row

    def batches(self, follow=False):
        done = self.folder / "finish.txt"
        require(follow or done.exists(), "incomplete capture; only use --follow during capture")
        seq = dict.fromkeys(SUFFIX, 0)
        with (self.folder / "events.csv").open("rb") as file:
            while True:
                require(not (self.folder/"failed.txt").exists(), "collector reported failure")
                batch = {v: [] for v in SUFFIX}
                closed = done.exists()
                for _ in range(256):
                    offset = file.tell()
                    line = file.readline(4097)
                    require(len(line) <= 4096, "oversized record")
                    if not line.endswith(b"\n"):
                        require(not closed or not line, "truncated capture")
                        file.seek(offset)
                        break
                    venue, row = self.parse(line, seq)
                    batch[venue].append(row)
                if any(batch.values()):
                    yield batch
                elif closed:
                    require(done.read_text(encoding="ascii").split() == [str(n) for n in seq.values()],
                            "capture counts do not match")
                    return
                else:
                    time.sleep(.1)


def request(ws, capture, kind, **kwargs):
    ws.send(json.dumps(dict(v=1, sessionUs=capture.us, type=kind, **kwargs), separators=(",", ":")))
    reply = json.loads(ws.recv(timeout=15))
    require(reply.get("v") == 1 and reply.get("sessionUs") == capture.us, "wrong receiver session")
    return reply


def stream(ws, capture, follow=False):
    ack = request(ws, capture, "HELLO", symbols=capture.codes)["ack"]
    require(set(ack) == set(SUFFIX) and all(type(x) is int and x >= 0 for x in ack.values()), "invalid ACK")
    print("DB resume", ack, flush=True)
    counts = dict.fromkeys(SUFFIX, 0)
    last = time.monotonic()
    for batch in capture.batches(follow):
        for venue, rows in batch.items():
            counts[venue] += len(rows)
            unsent = [r for r in rows if int(r[1]) > ack[venue]]
            if not unsent:
                continue
            result = request(ws, capture, "BATCH", venue=venue, rows=unsent)
            require(result.get("venue") == venue and result.get("ack") == counts[venue], "wrong ACK")
            ack[venue] = counts[venue]
        if time.monotonic() - last > 5:
            print("DB ACK", ack, flush=True)
            last = time.monotonic()
    require(ack == counts, "DB ahead of source")
    return request(ws, capture, "SUMMARY")["totals"]


def transmit(capture, follow):
    from websockets.sync.client import connect
    from websockets.exceptions import ConnectionClosed
    uri = os.environ["MARKET_COMPARE_WSS"]
    target = urlsplit(uri)
    require(target.scheme == "wss" and target.hostname and not target.username and not target.password and
            not target.query and not target.fragment and target.path == PATH, "expected private comparison WSS")
    token, secret = (os.environ["MARKET_COMPARE_"+k] for k in ("TOKEN","SECRET"))
    ident = os.environ["MARKET_COMPARE_ID"]
    require(re.fullmatch("[A-Za-z0-9_-]{1,48}", ident) and token != secret and
            all(re.fullmatch("[A-Za-z0-9_-]{43,128}", t) for t in (token, secret)), "dedicated credentials required")
    headers = {"X-Collector-Id": ident, "Authorization": "Bearer "+token, "X-Live-Feed-Token": secret}
    tls = ssl.create_default_context(cafile=os.environ["MARKET_COMPARE_CA"])
    for retry in range(5):
        try:
            with connect(uri, ssl=tls, proxy=None, additional_headers=headers, compression=None,
                         max_size=32768, open_timeout=8, close_timeout=3) as ws:
                return stream(ws, capture, follow)
        except ssl.SSLError:
            raise
        except (OSError, ConnectionClosed) as error:
            if retry == 4 or isinstance(error, ConnectionClosed) and error.rcvd and error.rcvd.code >= 1003:
                raise
            time.sleep(2**retry)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("folder", type=Path)
    parser.add_argument("--follow", action="store_true")
    parser.add_argument("--send", action="store_true", help="forward to the isolated comparison server")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    from report import analyze
    source = Capture(args.folder)
    if args.follow and not args.send:
        parser.error("--follow needs --send")
    destination = args.output.resolve()
    require(source.folder.resolve() not in (destination, *destination.parents), "keep output outside the capture")
    destination.mkdir(parents=True, exist_ok=False)
    totals = transmit(source, args.follow) if args.send else None
    outcome = analyze(source, destination, totals)
    print(outcome, destination)
    raise SystemExit(0 if outcome == "MATCH" else 2)
