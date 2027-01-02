"""Offline session playback. Emit ordered T/B/I events as JSONL, with no network credentials."""
import argparse
from collections import Counter
from contextlib import ExitStack
import json
import sys
import time
from zipfile import ZipFile

from rows import FILES, Merge


def play(path, speed, emit, limit=None, clock=time.monotonic_ns, sleep=time.sleep):
    if speed not in (1, 10) or limit is not None and limit < 1:
        raise ValueError("expected speed 1 or 10 and a positive event limit")
    counts = Counter()
    with ZipFile(path) as archive, ExitStack() as files:
        root, = [x[:-len("ticks.csv")] for x in archive.namelist()
                 if x.startswith("data/20261230/mock_") and x.endswith("/ticks.csv")]
        meta = dict(line.split("=", 1) for line in archive.read(root+"session.txt").decode().splitlines() if "=" in line)
        if int(meta["queue_drops"]) or int(meta["write_error"]):
            raise ValueError("incomplete recording")
        merged = Merge({name: files.enter_context(archive.open(root+name)) for name in FILES})
        seq = 0
        while (reader := merged.next()) is not None:
            number, row = reader.pop()
            if number != seq+1 or row[3] != "20261230":
                raise ValueError(f"expected {seq+1} on 20261230")
            received = int(row[2])
            if not seq:
                first, start = received, clock()
            wait = start+(received-first)*1000//speed-clock()
            if wait > 0:
                sleep(wait/1e9)
            emit(row)
            counts[row[0]] += 1
            seq = number
            if limit == number:
                return counts
        if seq != int(meta["last_seq"]):
            raise ValueError("truncated recording")
    return counts


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive")
    parser.add_argument("--speed", required=True, type=int, choices=[1,10])
    parser.add_argument("--limit", type=int)
    args = parser.parse_args()
    counts = play(args.archive, args.speed, lambda row: print(json.dumps(row, separators=(",",":")), flush=True), args.limit)
    print(dict(counts), file=sys.stderr)
