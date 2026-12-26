"""Probe trades, classified by source TR. The session code is not a venue."""
from collections import Counter, defaultdict
import re
from statistics import median

KRX, NXT, UN = CHANNELS = ("H0STCNT0", "H0NXCNT0", "H0UNCNT0")
NAMES = {KRX: "KRX", NXT: "NXT", UN: "통합"}


# Public quotes. Capture top of book only, never infer trade venue from auction fields.
PRIMARY, SECONDARY = "005930", "000660"
BOOKS = {"H0STASP0": KRX, "H0NXASP0": NXT, "H0UNASP0": UN}


BOOK_WIDTHS = {"H0STASP0": (62, 63), "H0NXASP0": (62, 65), "H0UNASP0": (66,)}


def trade_rows(tr, fields, n):
    if fields[-1] == "" and (len(fields) % n or len(fields) == n*47+1):
        fields = fields[:-1]
    width, rem = divmod(len(fields), n)
    if rem or not 46 <= width <= 64:
        raise ValueError("trade layout")
    rows = []
    for i in range(0, len(fields), width):
        f = [x.strip() for x in fields[i:i+width]]
        if (f[0] not in (PRIMARY, SECONDARY) or not re.fullmatch(r"[0-9]{8}", f[33])
                or not re.fullmatch(r"(?:[01][0-9]|2[0-3])[0-5][0-9][0-5][0-9]", f[1])
                or not all(re.fullmatch(r"[0-9]{1,18}", f[j]) for j in (2, 12, 13))
                or not int(f[12]) or not int(f[2])):
            raise ValueError("trade fields")
        # Keep short public codes only. Unknown suffixes require schema confirmation.
        codes = [s if re.fullmatch("[a-zA-Z0-9_-]{0,12}", s) else "?" for s in f[46:]]
        rows.append(dict(tr=tr, symbol=f[0], day=f[33], clock=f[1], price=int(f[2]),
                         qty=int(f[12]), cumulative=int(f[13]), width=width,
                         turnover=int(f[14]) if re.fullmatch(r"[0-9]{1,20}", f[14]) else None,
                         phase=codes[0] if codes else "", extra=codes[1:],
                         regular=width == 47 and (f[34], f[35], f[43], f[46]) == ("20", "N", "0", "2")))
    return rows


def fingerprint(row):
    return row["clock"], row["price"], row["qty"]


def comparison(groups, modes, ack):
    out = ["\n삼성전자 005930 체결 비교 · 10:00~10:10 KST",
           "승인 횟수 " + " / ".join(f"{NAMES[tr]} {ack[tr,'005930']}" for tr in CHANNELS)]
    if "solo" in modes:
        out.append("구독 한도 감지 · 체결 전용 전환 시도. 해당 공백은 VI 비교에서 제외.")
    if "combined" in modes:
        out.append("기존 구독과 같은 연결에서 체결가 3건 승인")
    out.append("통합 MARKET_CLS_CODE는 장 구분. 명세상 체결 거래소 필드는 확인되지 않음.")
    usable = 0
    for gen, group in sorted(groups.items()):
        out.append(f"연결 {gen} · 세 채널 동시 승인 이후")
        for tr in CHANNELS:
            data = group[tr]
            widths = Counter(r["width"] for r in data)
            out.append(f"  {NAMES[tr]} {len(data)}건 / 필드 수별 건수 {dict(widths)}")
        if not all(group.values()):
            continue
        lo = max(min(r["clock"] for r in rows) for rows in group.values())
        hi = min(max(r["clock"] for r in rows) for rows in group.values())
        streams = {tr: [r for r in rows if lo < r["clock"] < hi] for tr, rows in group.items()}
        if not all(streams.values()):
            continue
        usable += 1
        out.append(f"  공통 체결시각 {lo}~{hi} (양 끝 초 제외)")
        for tr, rows in streams.items():
            volume = sum(r["qty"] for r in rows)
            delta = rows[-1]["cumulative"] - rows[0]["cumulative"] + rows[0]["qty"]
            out.append(f"  {NAMES[tr]} {len(rows)}건 / 체결량 합 {volume}주 / 누적량 기준 {delta}주")
        separate = streams[KRX] + streams[NXT]
        combined = streams[UN]
        a, b = (Counter(map(fingerprint, rows)) for rows in (separate, combined))
        out.append(f"  초·가격·수량 일치 {sum((a&b).values())}건 / 개별에만 {sum((a-b).values())}건"
                   f" / 통합에만 {sum((b-a).values())}건")
        unique = {fingerprint(r): r for r in separate if a[fingerprint(r)] == b[fingerprint(r)] == 1}
        lags, labels = defaultdict(list), defaultdict(Counter)
        for r in combined:
            other = unique.get(fingerprint(r))
            if other:
                tr = other["tr"]
                lags[tr].append((r["received_ns"]-other["received_ns"])/1e6)
                labels[tr][(r["phase"], *r["extra"])] += 1
        for tr in (KRX, NXT):
            diffs = sorted(lags[tr])
            if not diffs:
                out.append(f"  {NAMES[tr]} 일대일 표본 없음")
                continue
            out.append(f"  통합 수신 − {NAMES[tr]} 수신 {len(diffs)}건 / 중앙값 {median(diffs):+.3f}ms"
                       f" / p95 {diffs[(95*len(diffs)-1)//100]:+.3f}ms")
            out.append(f"  {NAMES[tr]}와 대응한 통합 (장 구분, 추가 필드) 상위 5개 {labels[tr].most_common(5)}")
    if not usable:
        out.append("세 채널 공통 표본 부족 · 판정 보류")
    out.append("중복은 횟수만큼 대조. 일대일 표본만 로컬 수신 시차 계산. 일치해도 통합 단독 분리 가능성은 별도 검증.")
    return out


def book_rows(tr, fields, n):
    widths = BOOK_WIDTHS[tr]
    if fields[-1] == "" and len(fields) not in [n*w for w in widths]:
        fields = fields[:-1]
    width, rem = divmod(len(fields), n)
    if rem or width not in widths:
        raise ValueError("book layout")
    for i in range(0, len(fields), width):
        symbol, clock, ask, bid, aq, bq = (fields[i+j].strip() for j in (0, 1, 3, 13, 23, 33))
        if (symbol != PRIMARY or not re.fullmatch(r"(?:[01][0-9]|2[0-3])[0-5][0-9][0-5][0-9]", clock)
                or not all(re.fullmatch("[0-9]{1,12}", v) for v in (ask, bid, aq, bq))):
            raise ValueError("book fields")
        yield dict(tr=tr, symbol=symbol, clock=clock, ask=int(ask), bid=int(bid),
                   ask_qty=int(aq), bid_qty=int(bq), width=width,
                   regular=fields[i+2].strip() == "0" and
                   (BOOKS[tr] != KRX or (width == 63 and fields[i+62].strip() == "2")))
