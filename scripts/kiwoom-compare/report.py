"""Compare official integrated events to the two primary streams, never add them to primary volume."""
from collections import Counter
from contextlib import closing
import csv
import html
import json
import sqlite3

VENUES = ("KRX", "NXT", "INTEGRATED")
MAX_SKEW_US = 500_000


def levels(row):
    # Preserve missing and one-sided depth as uncomparable, not a confirmed zero-price quote.
    sides = []
    for pos in (6, 8):
        side = {}
        for p in range(pos, 46, 4):
            price, size = abs(int(row[p] or 0)), int(row[p+1] or 0)
            if not price and not size:
                continue
            if not price or not size or price in side:
                return None
            side[price] = size
        if not side:
            return None
        sides.append(side)
    return sides


def depth(sides):
    if not sides:
        return None
    return [sorted(side.items(), reverse=(i == 1))[:10] for i, side in enumerate(sides)]


def merged(left, right):
    if left and right:
        return depth([Counter(a)+Counter(b) for a, b in zip(left, right)])


def compare_books(db, code, stats, log):
    query = """SELECT k.t, k.us, n.us, a.us, k.depth, n.depth, a.depth FROM books k
        LEFT JOIN books n ON n.t=k.t AND n.code=:s AND n.venue='NXT'
        LEFT JOIN books a ON a.t=k.t AND a.code=:s AND a.venue='INTEGRATED'
        WHERE k.code=:s AND k.venue='KRX'"""
    # One final snapshot per exchange second. Require all three callbacks and close receipt times.
    total = db.execute("SELECT count(DISTINCT t) FROM books WHERE code=?", (code,)).fetchone()[0]
    compared = 0
    for second, k, n, a, left, right, integrated in db.execute(query, {"s": code}):
        if None in (k, n, a) or max(k,n,a)-min(k,n,a) > MAX_SKEW_US:
            continue
        expected = merged(json.loads(left), json.loads(right))
        actual = depth(json.loads(integrated))
        if not expected or not actual:
            continue
        compared += 1
        if expected != actual:
            stats["book_diff"] += 1
            log.writerow((code, "BOOK", second, json.dumps(expected), json.dumps(actual)))
    stats["book_compared"] = compared
    stats["book_skipped"] = total - compared


def compare_trades(db, code, stats, log):
    # Multiset counts retain identical prints within one second. Never use cumulative quantity as a delta.
    for t, price, qty, k, n, ak, an, unknown in db.execute("""
        SELECT t,p,q,sum(v='KRX'),sum(v='NXT'),sum(v='AL_KRX'),sum(v='AL_NXT'),sum(v='AL_UNKNOWN')
        FROM prints WHERE code=? GROUP BY t,p,q""", (code,)):
        actual = ak + an + unknown
        missing = max(0, k + n - actual)
        extra = max(0, actual - k - n)
        stats["missing_integrated"] += missing
        stats["extra_integrated"] += extra
        # A known attribution can contradict both legs even with identical total volume.
        wrong = max(0, max(0, ak-k) + max(0, an-n) - extra)
        stats["venue_diff"] += wrong
        if missing or extra or wrong:
            log.writerow((code, "TRADE", t, f"{price}x{qty} KRX={k} NXT={n}",
                          f"{price}x{qty} KRX={ak} NXT={an} unknown={unknown}"))


def analyze(capture, output, server=None):
    stats = {c: Counter() for c in capture.codes}
    fid = Counter()
    with closing(sqlite3.connect("")) as db, (output/"differences.csv").open("w", newline="", encoding="utf-8-sig") as file:
        log = csv.writer(file)
        log.writerow(("symbol", "kind", "time_kst", "primary", "integrated"))
        db.executescript("""
            CREATE TABLE prints(code,t,p,q,v);
            CREATE TABLE books(code,t,venue,us,depth, PRIMARY KEY(code,t,venue)) WITHOUT ROWID;
        """)
        for batch in capture.batches():
            for venue, rows in batch.items():
                for row in rows:
                    kind, _, stamp, _, code, t = row[:6]
                    s = stats[code]
                    s[venue+"_"+kind] += 1
                    if kind == "T":
                        price, qty = abs(int(row[6])), abs(int(row[7]))
                        origin = row[-1]
                        fid[origin or "(empty)"] += 1
                        label = venue
                        if origin not in ("KRX","NXT"):
                            s["unclassified"] += 1
                        if venue == "INTEGRATED":
                            label = "AL_" + (origin if origin in ("KRX","NXT") else "UNKNOWN")
                        elif origin in ("KRX","NXT") and origin != venue:
                            s["venue_diff"] += 1
                            log.writerow((code,"FID9081",t,venue,origin))
                        s[venue+"_qty"] += qty
                        db.execute("INSERT INTO prints VALUES(?,?,?,?,?)",(code,t,price,qty,label))
                    else:
                        db.execute("""INSERT INTO books VALUES(?,?,?,?,?) ON CONFLICT(code,t,venue)
                            DO UPDATE SET us=excluded.us,depth=excluded.depth WHERE excluded.us >= books.us""",
                                   (code,t,venue,int(stamp),json.dumps(levels(row))))
        db.execute("CREATE INDEX print_group ON prints(code,t,p,q)")
        local = {}
        for venue in VENUES:
            local[venue] = dict(rows=sum(s[venue+"_T"]+s[venue+"_B"] for s in stats.values()),
                bars=[dict(symbol=c,trades=s[venue+"_T"],volume=s[venue+"_qty"])
                      for c,s in sorted(stats.items()) if s[venue+"_T"]])
        for code,s in stats.items():
            compare_trades(db,code,s,log)
            compare_books(db,code,s,log)
            s["volume_delta"] = s["INTEGRATED_qty"]-s["KRX_qty"]-s["NXT_qty"]
            if any(not s[v+"_"+kind] for v in VENUES for kind in ("T","B")):
                s["status"] = "MISSING"
            elif any(s[k] for k in ("missing_integrated","extra_integrated","venue_diff","book_diff","volume_delta")):
                s["status"] = "DIFF"
            elif not s["book_compared"] or s["unclassified"]:
                s["status"] = "INCONCLUSIVE"
            else:
                s["status"] = "MATCH"
    result = "MATCH" if all(s["status"]=="MATCH" for s in stats.values()) else "REVIEW"
    db_check = "OFFLINE" if server is None else "MATCH" if server == local else "DIFF"
    if db_check == "DIFF":
        result = "DB_DIFF"
    fields = ["status"] + [v+"_"+k for v in VENUES for k in ("T","B","qty")] + [
        "missing_integrated","extra_integrated","venue_diff","unclassified","volume_delta",
        "book_compared","book_diff","book_skipped"]
    details = {c: {f:s[f] for f in fields} for c,s in stats.items()}
    (output/"summary.json").write_text(json.dumps(dict(sessionUs=capture.us, date=capture.date, result=result,
        database=db_check, local=local, server=server, fid9081=fid, symbols=details),indent=2,sort_keys=True),encoding="utf-8")
    with (output/"symbols.csv").open("w", newline="", encoding="utf-8-sig") as file:
        table = csv.writer(file)
        table.writerow(["symbol",*fields])
        for code,s in details.items():
            table.writerow([code,*s.values()])
    render(output,capture,stats,result,db_check)
    return result


def render(output,capture,stats,result,db_check):
    def cell(x):
        return "<td>"+html.escape(str(x))+"</td>"
    rows = []
    for c,s in stats.items():
        parts = [c, s["status"]] + [f"{s[v+'_T']:,} / {s[v+'_B']:,}" for v in VENUES]
        parts += [s["volume_delta"], s["missing_integrated"], s["extra_integrated"], s["venue_diff"],
                  s["unclassified"], s["book_compared"], s["book_diff"], s["book_skipped"]]
        rows.append(f'<tr class="{s["status"]}">' + "".join(map(cell,parts))+"</tr>")
    (output/"report.html").write_text("""<!doctype html><html lang="ko"><meta charset="utf-8">
<title>키움 10종목 비교 결과</title>
<style>body{margin:4%;font:15px system-ui;color:#142941;background:#f5f8fc}
table{border-collapse:collapse;background:white;width:100%;font-variant-numeric:tabular-nums}
th,td{padding:12px 8px;text-align:right;white-space:nowrap;border-bottom:1px solid #dee6ef}
th{background:#18344e;color:white}td:nth-child(2){color:#a34409;font-weight:700}
.MATCH td:nth-child(2){color:#066b5b}p{line-height:1.7}</style>""" +
        f"<h1>KRX · NXT · 통합 시세 비교 &nbsp; {result}</h1><p>{capture.date} KST · 세션 {capture.us} · DB 대조 {db_check}</p>" +
        "<p>경로별 숫자는 체결 건수 / 호가 건수입니다. 거래량 차이는 통합에서 KRX와 NXT의 합을 뺀 값입니다.</p>" +
        "<table><thead><tr>" + "".join("<th>"+s+"</th>" for s in
        ["종목","결과","KRX","NXT","통합","거래량 차이","통합 누락 후보","통합 추가 후보","거래소 차이","출처 미확인","호가 비교","호가 차이","비교 제외"]) +
        "</tr></thead><tbody>"+"".join(rows)+"</tbody></table>"+
        "<p>호가는 같은 거래소 시각(초)의 마지막 양방향 표본 중 세 경로 수신 시각 차이가 500ms 이내인 경우만 대조합니다. "
        "시각 차이와 경로별 갱신 주기에 따라 불일치가 생길 수 있습니다. MATCH는 비교한 표본만 일치한다는 의미입니다.</p>"
        '<p><a href="differences.csv">불일치 상세</a> · <a href="symbols.csv">종목별 CSV</a> · <a href="summary.json">서버 대조 결과</a></p></html>',encoding="utf-8")
