"""Build a dated share count file from a local export. No API or account access."""
import argparse
import csv
from datetime import date
import os
from pathlib import Path
import re
from tempfile import NamedTemporaryFile


def convert(source: Path, directory: Path, day: date, encoding="utf-8-sig") -> Path:
    records = {}
    with source.open(encoding=encoding, newline="") as data:
        rows = csv.DictReader(data)
        fields = rows.fieldnames or []
        if not {"종목코드", "상장주식수"}.issubset(fields) or len(set(fields)) != len(fields):
            raise ValueError("종목코드와 상장주식수(주 단위) 열이 필요합니다.")
        for row in rows:
            for field in ("기준일", "거래일자", "일자", "기준일자"):
                if field in row and (row[field] or "").strip().replace("/", "-") not in (
                        day.isoformat(), day.strftime("%Y%m%d")):
                    raise ValueError(f"{rows.line_num}행의 기준일을 확인하세요.")
            symbol = (row["종목코드"] or "").strip()
            shares = (row["상장주식수"] or "").strip()
            if (None in row or not re.fullmatch(r"[0-9A-Z]{6}", symbol) or symbol in records
                    or not re.fullmatch(r"(?:[0-9]+|[0-9]{1,3}(?:,[0-9]{3})+)", shares)):
                raise ValueError(f"{rows.line_num}행의 종목코드, 중복 또는 주식 수를 확인하세요.")
            count = int(shares.replace(",", ""))
            if not 0 < count <= 2**63 - 1 or len(records) >= 10_000:
                raise ValueError("상장주식 수 또는 종목 수가 허용 범위를 벗어났습니다.")
            records[symbol] = count
    if not records:
        raise ValueError("종목이 없습니다.")
    folder = directory / "listed-shares"
    folder.mkdir(parents=True, exist_ok=True)
    target = folder / f"{day.isoformat()}.csv"
    # Never replace an already published session or expose a partially written CSV.
    with NamedTemporaryFile(mode="w", dir=folder, newline="", encoding="utf-8", delete=False) as output:
        temporary = Path(output.name)
    try:
        with temporary.open("w", newline="", encoding="utf-8") as output:
            writer = csv.writer(output)
            writer.writerow(("tradingDay", "symbol", "listedShares"))
            writer.writerows((day, symbol, records[symbol]) for symbol in sorted(records))
        os.link(temporary, target)
    finally:
        temporary.unlink(missing_ok=True)
    return target


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("directory", type=Path, help="market.collector.history-directory 아래 live 또는 mock 경로")
    parser.add_argument("--day", required=True, type=date.fromisoformat)
    parser.add_argument("--encoding", choices=("utf-8-sig", "cp949"), default="utf-8-sig")
    args = parser.parse_args()
    print(convert(args.source, args.directory, args.day, args.encoding))
