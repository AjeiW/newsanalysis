import json
import time
import unittest
from unittest.mock import patch

import httpx
import sqlalchemy as sa

from . import fund_source as src
from .database import engine_for, fund_details, fund_navs, fund_watch, funds, source_state
from .funds import ensure_directory, latest, refresh_watch, sync


def batch(*points):
    return dict(ErrCode=0, PageIndex=1, Data={"LSJZList": [
        dict(FSRQ=d, DWJZ=n, LJJZ="1.3000", JZZZL="-0.12") for d, n in points]})


class FundTest(unittest.TestCase):
    def setUp(self):
        self.db = engine_for("sqlite://")
        self.addCleanup(self.db.dispose)
        self.now = int(time.time())
        self.code = "110022"

    def test_catalog_and_identity_validation(self):
        data = [["000001", "hx", "华夏成长混合", "混合型-灵活", ""],
                ["510300", "etf", "沪深300ETF", "指数型-股票", ""]]
        rows = src.catalog("\ufeffvar r = " + json.dumps(data) + ";")
        self.assertEqual([row["market"] for row in rows], ["场外基金", "场内 ETF"])
        self.assertEqual(src.market("沪深300ETF联接A", "指数型-股票"), "场外基金")
        self.assertFalse(src.market("恒生ETF", "指数型-股票"))
        with self.assertRaises(ValueError):
            src.catalog("var r = [];alert('bad')")
        with self.assertRaises(ValueError):
            src.profile("000001", "<table><th>基金代码</th><td>110022</td></table>")
        with self.assertRaises(ValueError):
            src.fees("000001", "<title>样本(110022)基金费率</title>")

    def test_f10_tables_and_rates(self):
        info = src.profile(self.code, """<table><tr><th>基金全称</th><td>消费基金</td>
            <th>基金代码</th><td>110022（前端）<th>业绩比较基准</th><td>基准A + B</td></tr></table>""")
        self.assertEqual(info["benchmark"], "基准A + B")
        fees = src.fees(self.code, """<title>样本(110022)基金费率</title>
            <label>认购费率</label><table><tr><td>初次</td><td>2%</td></tr></table>
            <label>申购费率（前端）</label><table><tr><td>一档</td><td>1% | 0.1%</td></tr></table>
            <label>赎回费率<a name="shfl"></a></label><table><tr><td>短期</td><td>1.5%</td></tr></table>""")
        self.assertEqual(fees, {"buy":[["一档", "1% | 0.1%"]], "sell":[["短期", "1.5%"]]})

    def test_nav_alignment_and_bad_records(self):
        script = """var fS_code="110022";var Data_ACWorthTrend=[[1704038400000,1.3]];
            var Data_netWorthTrend=[{"x":1704038400000,"y":3.8628999999999998,"equityReturn":-0.2}];"""
        row = src.history(self.code, script)["2024-01-01"]
        self.assertEqual((row["unit"], row["total"], row["change"]), ("3.8629", "1.3", "-0.2"))
        with self.assertRaises(ValueError):
            src.history("510300", script)
        for data in (batch(("2099-01-01", "1")), batch(("2024-01-01", "NaN")),
                     batch(("2024-01-01", "1"), ("2024-01-01", "2")), batch(("2024-01-01", "0"))):
            with self.assertRaises(ValueError):
                src.recent(data)

    @patch("backend.funds.time.sleep")
    @patch("backend.funds.httpx.Client")
    def test_incremental_revision_cache_and_watch_refresh(self, client, _):
        with self.db.begin() as conn:
            conn.execute(funds.insert().values(code=self.code, name="样本", kind="股票型",
                                               market="场外基金", initials="YB"))
            conn.execute(source_state.insert().values(source="fund_catalog", last_ok=self.now,
                                                       next_try=self.now + 20000))
            conn.execute(fund_watch.insert().values(email="test@example.org", code=self.code))
            conn.execute(fund_details.insert().values(code=self.code, profile_at=self.now, full_at=self.now))
            conn.execute(fund_navs.insert().values(code=self.code, day="2024-01-01", unit="1",
                                                    source="trend", fetched=self.now - 100))
        get = client.return_value.__enter__.return_value.get
        get.return_value.raise_for_status.return_value.json.return_value = batch(
            ("2024-01-02", "1.03"), ("2024-01-01", "1.01"))
        refresh_watch(self.db)
        self.assertEqual(get.call_count, 1)
        sync(self.db, self.code)
        self.assertEqual(get.call_count, 1)
        with patch("backend.funds.time.time", return_value=self.now + 4000):
            sync(self.db, self.code)
        self.assertEqual(get.call_count, 2)
        with self.db.connect() as conn:
            self.assertEqual(conn.scalar(sa.select(sa.func.count()).select_from(fund_navs)), 3)
            self.assertEqual(latest(conn, self.code)["2024-01-01"]["unit"], "1.01")
        get.side_effect = httpx.ReadTimeout("timeout")
        with patch("backend.funds.time.time", return_value=self.now + 8000):
            self.assertIn("未更新", sync(self.db, self.code)["message"])
        with self.db.connect() as conn:
            self.assertEqual(len(latest(conn, self.code)), 2)

    @patch("backend.funds.httpx.Client")
    def test_fund_outage_does_not_keep_requesting_other_codes(self, client):
        get = client.return_value.__enter__.return_value.get
        get.side_effect = httpx.ReadTimeout("timeout")
        with self.assertLogs("brief", level="WARNING"):
            for code in ("110022", "510300", "159915"):
                sync(self.db, code)
        before = get.call_count
        self.assertIn("暂停", sync(self.db, "000001")["message"])
        self.assertEqual(before, get.call_count)

    @patch("backend.funds.httpx.Client")
    def test_bad_directory_preserves_existing_codes(self, client):
        with self.db.begin() as conn:
            conn.execute(source_state.insert().values(source="fund_catalog", last_ok=1))
            conn.execute(funds.insert().values(code=self.code, name="样本", kind="股票型",
                                               market="场外基金", initials="YB"))
        client.return_value.__enter__.return_value.get.return_value.raise_for_status.return_value.text = "var r=[];"
        self.assertTrue(ensure_directory(self.db)["message"])
        with self.db.connect() as conn:
            self.assertEqual(conn.scalar(sa.select(funds.c.code)), self.code)
