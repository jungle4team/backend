"""Read-only CSV relay. One in-flight bounded frame. Only the database ACK advances the checkpoint."""
import argparse
from contextlib import ExitStack
import json
import os
from pathlib import Path
import re
import ssl
import time
from urllib.parse import urlsplit

from rows import FILES, Merge


def exchange(socket, payload):
    wire = json.dumps({"v": 1, **payload}, separators=(",", ":"), ensure_ascii=True)
    if len(wire) > 512 * 1024:
        raise ValueError("oversized frame")
    socket.send(wire)
    response = json.loads(socket.recv(timeout=15))
    ack = response["ack"]
    if response["type"] != "ACK" or response["v"] != 1 or type(ack) is not int or ack < 0:
        raise ValueError("invalid ACK or sequence gap")
    return ack


def pulse(folder):
    # The extension emits one line per second from the Windows timer, never from the network thread.
    with (folder/"operation.csv").open("rb") as src:
        src.seek(max(0, os.fstat(src.fileno()).st_size - 256))
        lines = src.read().splitlines(keepends=True)
    for line in reversed(lines):
        if not line.endswith(b"\n") or not line[:1].isdigit():
            continue
        at, received, code = line.decode("ascii").strip().split(",")
        if not -3_000_000 <= time.time_ns()//1000 - int(at) <= 5_000_000:
            break
        return {"receivedUs": int(received), "code": code} if code else None
    raise ConnectionError("stale OCX pulse")


def stream(socket, folder, checkpoint, follow):
    if not re.fullmatch(r"mock_[0-9]{16}", folder.name):
        raise ValueError("expected original mock session folder")
    session = int(folder.name[5:])
    ack = exchange(socket, {"type":"HELLO", "sessionUs":session, "source":"KIWOOM_MOCK_KRX"})
    saved = json.loads(checkpoint.read_text()) if checkpoint.exists() else {}
    if saved.get("session") != session or saved.get("ack",0) > ack:
        saved = {}
    seq = saved.get("ack",0)
    with ExitStack() as stack:
        streams = {f:stack.enter_context((folder/f).open("rb")) for f in FILES if (folder/f).exists()}
        if not {"ticks.csv","orderbook.csv"} <= streams.keys() or (follow and len(streams)!=3):
            raise ValueError("missing input files")
        reader = Merge(streams,saved.get("offsets"))
        initial = {name: os.fstat(file.fileno()).st_size for name,file in streams.items()}
        last_save = last_send = gap_since = 0
        tail = False
        had_operation = False
        while True:
            if follow and not tail and seq >= ack:
                tail = all(offset >= initial[k] for k,offset in reader.offsets().items())
            rows, size = [], 0
            while len(rows) < 512 and size < 480_000:
                item = reader.next()
                if item is None:
                    break
                if item.row[0] != seq + 1:
                    # Three files are flushed consecutively. An earlier record may be in the next write.
                    if not follow or (gap_since and time.monotonic()-gap_since>3):
                        raise ValueError(f"missing or repeated source seq {seq+1}")
                    gap_since = gap_since or time.monotonic()
                    break
                gap_since = 0
                seq, event = item.pop()
                if seq > ack:
                    rows.append(event)
                    size += sum(map(len,event)) + len(event)*3 + 3
            if rows or (follow and time.monotonic()-last_send>=2):
                msg = {"type":"TAIL" if tail else "BACKFILL","rows":rows}
                if tail:
                    op = pulse(folder)
                    if op:
                        msg["operation"] = op
                        had_operation = True
                    elif had_operation:
                        # The OCX re-registered. Discard the previous market phase at the server.
                        raise ConnectionError("market state reset")
                new_ack = exchange(socket,msg)
                if new_ack != max(seq, ack):
                    raise ValueError("unexpected ACK")
                ack = new_ack
                last_send = time.monotonic()
                if seq == ack and last_send-last_save >= 1:
                    tmp=checkpoint.with_suffix(".tmp")
                    tmp.write_text(json.dumps({"session": session, "ack": ack, "offsets":reader.offsets()}))
                    tmp.replace(checkpoint)
                    last_save = last_send
            if not rows:
                if not follow or (folder/"session.txt").exists():
                    meta = dict(line.split("=",1) for line in (folder/"session.txt").read_text().splitlines() if "=" in line)
                    if int(meta["last_seq"]) != ack or seq != ack or int(meta["queue_drops"]) or int(meta["write_error"]):
                        raise ValueError("incomplete session")
                    return ack
                time.sleep(0.05)


def main():
    from websockets.sync.client import connect
    from websockets.exceptions import ConnectionClosed
    parser=argparse.ArgumentParser()
    parser.add_argument("folder", type=Path)
    parser.add_argument("checkpoint", type=Path)
    parser.add_argument("--follow",action="store_true",help="Only for active patched mock collector")
    args=parser.parse_args()
    url=os.environ["KIWOOM_WSS"]
    dest=urlsplit(url)
    if (dest.scheme!="wss" or not dest.hostname or dest.username or dest.password
            or dest.query or dest.fragment or dest.path!="/internal/kiwoom/v1"):
        raise ValueError("invalid internal WSS destination")
    if args.folder.resolve() in args.checkpoint.resolve().parents:
        raise ValueError("keep checkpoint outside collector folder")
    headers={"X-Collector-Id":os.environ["MARKET_COLLECTOR_ID"],
             "Authorization":"Bearer "+os.environ["MARKET_COLLECTOR_TOKEN"]}
    tls=ssl.create_default_context(cafile=os.environ.get("KIWOOM_CA_FILE"))
    delay=1
    while True:
        try:
            with connect(url,ssl=tls,additional_headers=headers,proxy=None,max_size=4096,compression=None,
                         open_timeout=10,close_timeout=3) as socket:
                print("completed",stream(socket,args.folder,args.checkpoint,args.follow))
                return
        except ssl.SSLCertVerificationError:
            raise SystemExit("TLS verification failed. Check the server name and trusted CA.")
        except (ConnectionClosed, ConnectionError, TimeoutError, OSError) as error:
            if isinstance(error, ConnectionClosed) and error.rcvd and error.rcvd.code in (1003, 1007, 1008, 1009):
                raise SystemExit("Collector rejected the frame. Check the session and source files.")
            print(type(error).__name__, "reconnecting in",delay,flush=True)
            time.sleep(delay)
            delay=min(15,delay*2)


if __name__=="__main__":
    main()
