"""Offline audit. Reads a signed-field KRX collector ZIP directly, without extracting it."""
import argparse
import csv
import io
import zipfile
from collections import Counter
from contextlib import ExitStack
from rows import FILES, Merge


def audit(path, day):
    with zipfile.ZipFile(path) as archive, ExitStack() as stack:
        roots = [name[:-len("ticks.csv")] for name in archive.namelist()
                 if name.startswith(f"data/{day}/mock_") and name.endswith("/ticks.csv")]
        if len(roots) != 1:
            raise ValueError("expected one session")
        root = roots[0]
        meta = dict(line.split("=", 1) for line in archive.read(root+"session.txt").decode().splitlines() if "=" in line)
        merged = Merge({name: stack.enter_context(archive.open(root+name)) for name in FILES
                        if root+name in archive.namelist()})
        counts, bars = Counter(), {}
        seq = 0
        while (reader := merged.next()) is not None:
            number, event = reader.pop()
            if number != seq + 1 or event[3] != day:
                raise ValueError(f"expected {seq+1} on {day}")
            seq = number
            counts[event[0]] += 1
            if event[0] != "T":
                continue
            price, volume = abs(int(event[6])), abs(int(event[7]))
            key = event[4], event[5][:4]
            bar = bars.setdefault(key, [price, price, price, price, 0, 0])
            bar[1] = max(bar[1], price)
            bar[2] = min(bar[2], price)
            bar[3] = price
            bar[4] += volume
            bar[5] += 1
        if seq != int(meta["last_seq"]) or int(meta["queue_drops"]) or int(meta["write_error"]):
            raise ValueError("session incomplete")
        print(day, seq, dict(counts), "bars", len(bars), flush=True)
        with archive.open(root+"minutes.csv") as file:
            rows = csv.reader(io.TextIOWrapper(file, encoding="utf-8-sig"))
            next(rows)
            for date, symbol, minute, *values in rows:
                if date != day or bars.pop((symbol, minute)) != list(map(int, values)):
                    raise ValueError(f"candle mismatch {symbol} {minute}")
        if bars:
            raise ValueError("extra bars")
        print("All OHLCV and counts match")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("archive")
    parser.add_argument("day")
    args = parser.parse_args()
    audit(args.archive, args.day)
