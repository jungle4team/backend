import tempfile
import unittest
from datetime import date
from pathlib import Path

from listed_shares import convert


class ListedSharesTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.source = self.root / "source.csv"
        self.day = date(2026, 12, 30)

    def test_exact_counts_with_leading_zero_and_no_overwrite(self):
        self.source.write_text('종목코드,상장주식수,기준일\n010140,"1,000,001",2026/12/30\n', encoding="cp949")
        target = convert(self.source, self.root, self.day, "cp949")
        self.assertEqual(target.read_text(encoding="utf-8"),
                         "tradingDay,symbol,listedShares\n2026-12-30,010140,1000001\n")
        with self.assertRaises(FileExistsError):
            convert(self.source, self.root, self.day, "cp949")

    def test_invalid_rows_never_publish_a_partial_snapshot(self):
        for row in ("000660,0,20261230", "005930,1,20261230", "010140,10,20261229",
                    "10140,1,20261230", '010140,"1,2",20261230'):
            self.source.write_text("종목코드,상장주식수,거래일자\n005930,200,20261230\n"+row,encoding="utf-8")
            with self.assertRaises(ValueError):
                convert(self.source, self.root, self.day)
        self.assertFalse((self.root / "listed-shares").exists())
