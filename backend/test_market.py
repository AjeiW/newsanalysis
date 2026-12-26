import math
import unittest
from datetime import datetime
from unittest.mock import patch

import httpx
import sqlalchemy as sa

from . import market, market_source as src
from .database import engine_for, fund_series

NOW = datetime(2026, 12, 19, 10, tzinfo=market.BEIJING)
DAYS = market.sessions(NOW)


class MarketTest(unittest.TestCase):
    def test_calendar_close_weekend_and_unknown(self):
        self.assertEqual((len(DAYS), DAYS[0], DAYS[-1]), (241, "2025-12-22", "2026-12-18"))
        self.assertEqual(market.sessions(NOW.replace(day=18, hour=15))[-1], "2026-12-17")
        self.assertEqual(market.sessions(NOW.replace(month=10, day=8))[-1], "2026-09-30")
        self.assertEqual(market.sessions(NOW.replace(year=2027, month=1, day=4))[-1], "2026-12-31")
        self.assertFalse(market.sessions(NOW.replace(year=2028)))

    def test_reinvestment_and_split(self):
        text = """<title>基金(000001)基金分红送配</title>
        <table><th>每10份分红</th><tr><td>2025</td><td>登记</td><td>2025-09-22</td>
        <td>每10份派现金0.1000元</td></tr></table>
        <table><th>拆分折算日</th><tr><td>2025</td><td>2025-09-23</td><td>拆分</td>
        <td>1:2</td></tr></table>"""
        actions = src.actions("000001", text)
        self.assertAlmostEqual(market.nav_factor(dict(unit="1.085"), dict(unit="1.092", change="1.57"),
                                                 actions["2025-09-22"]), 1.102 / 1.085)
        self.assertEqual(market.nav_factor(dict(unit="1.1"), dict(unit=".55", change="0"),
                                           actions["2025-09-23"]), 1)
        with self.assertRaises(ValueError):
            src.actions("000001", text.replace("0.1000", ""))
        with self.assertRaises(ValueError):
            market.nav_factor(dict(unit="1"), dict(unit=".5", change="0"), {})

    def test_reference_hand_calculation(self):
        values = market.metrics([100, 120, 90, 99])
        self.assertAlmostEqual(values["gain"], -1)
        self.assertAlmostEqual(values["drawdown"], -25)
        # Daily returns 12/60, -15/60, 6/60 have mean 1/60.
        variance = (11**2 + 16**2 + 5**2) / (60**2 * 2)
        self.assertAlmostEqual(values["volatility"], math.sqrt(variance * 252) * 100)
        self.assertIn("非合同基准", market.reference(dict(benchmark="沪深300指数*80%+债券*20%"))[1])
        self.assertEqual(market.reference(dict(target="创业板指数(价格)"))[0], "0.399006")

    def test_windows_gaps_and_stale(self):
        nav = {d: dict(unit="1", change="0") for d in DAYS}
        ref = {d: 10 for d in DAYS}
        ref[DAYS[-1]] = 11
        result = market.calculate(DAYS, nav, {}, None, ref, [])
        self.assertEqual([p["days"] for p in result["periods"]], list(market.WINDOWS))
        self.assertAlmostEqual(result["periods"][0]["excess"], -10)
        del nav[DAYS[-61]]
        del ref[DAYS[-3]]
        result = market.calculate(DAYS, nav, {}, None, ref, [])
        self.assertEqual(len(result["periods"]), 1)
        self.assertNotIn("reference", result["periods"][0])
        self.assertFalse(market.calculate(DAYS, nav, None, None, ref, [])["periods"])
        del nav[DAYS[-1]]
        self.assertFalse(market.calculate(DAYS, nav, {}, None, ref, [])["averages"])

    def test_etf_uses_adjusted_prices_and_real_liquidity(self):
        data = {d: dict(adjusted=2, close=3, lots=5, amount=1500) for d in DAYS}
        data[DAYS[-1]].update(adjusted=2.1, close=2.1)
        result = market.calculate(DAYS, {}, None, data, {}, [])
        self.assertAlmostEqual(result["periods"][0]["gain"], 5)
        self.assertEqual(result["periods"][0]["avg_amount"], 1500)
        self.assertAlmostEqual(result["averages"]["20"], 2.005)
        data[DAYS[-1]]["lots"] = 0
        self.assertFalse(market.calculate(DAYS, {}, None, data, {}, [])["periods"])

    def test_raw_fields_identity_and_validation(self):
        line = "2025-12-18,4.078,4.080,4.098,4.051,36164338,14715367199,1.16"
        response = dict(rc=0, data=dict(code="510300", market=1, klines=[line]))
        self.assertEqual(src.bars("1.510300", response)["2025-12-18"]["lots"], 36164338)
        with self.assertRaises(ValueError):
            src.bars("0.510300", response)
        for invalid in ([line, line], [line.replace("4.098", "4.0")], [line.replace("4.078", "NaN")]):
            response["data"]["klines"] = invalid
            with self.assertRaises(ValueError):
                src.bars("1.510300", response)

    def test_tencent_must_use_real_adjusted_series(self):
        data = [["2025-12-18", "4.078", "4.080", "4.098", "4.051", "36164338.000"]]
        def response(request):
            return httpx.Response(200, json={"code": 0, "data": {"sh510300": {"day": data}}})
        with httpx.Client(transport=httpx.MockTransport(response)) as client:
            with self.assertRaises(KeyError):
                src.tencent(client, "1.510300", True)
        self.assertIsNone(src.parse_rows(data, False)["2025-12-18"]["amount"])

    @patch("backend.market.src.tencent")
    @patch("backend.market.src.daily", side_effect=httpx.ReadTimeout("timeout"))
    def test_fallback_independent_cache_and_missing_amount(self, primary, backup):
        engine = engine_for("sqlite://")
        self.addCleanup(engine.dispose)
        backup.return_value = {d: dict(close=2, adjusted=2, lots=50, amount=None) for d in DAYS}
        warnings = []
        for _ in range(4):
            rows, _, name = market.quotes(engine, None, "1.510300", True, DAYS[-1], warnings)
            self.assertEqual(name, "腾讯")
        self.assertEqual(primary.call_count, 3)
        self.assertEqual(backup.call_count, 1)
        period = market.calculate(DAYS, {}, None, rows, {}, warnings)["periods"][0]
        self.assertNotIn("avg_amount", period)
        self.assertEqual(period["avg_lots"], 50)

    def test_disclosure_must_match_code_and_quarter(self):
        first = "<h4><a href='http://fund.eastmoney.com/110022.html'>样本</a>截止至：2025-09-30</h4>"
        table = """<table><th>股票代码</th><tr><td>1</td><td>600519</td><td>样本</td>
            <td>9.96%</td><td>80.00</td><td>100.00</td></tr></table>"""
        self.assertEqual(src.holdings("110022", first + table)["stocks"][0]["weight"], 9.96)
        with self.assertRaises(ValueError):
            src.holdings("110022", first + first.replace("09-30", "06-30") + table)
        row = dict(FUNDCODE="110022", TITLE="基金2025年第3季度报告",
                   PUBLISHDATEDesc="2025-10-27", PUBLISHDATE="2025-10-27T00:00:00", ID="AN1")
        info = src.report("110022", "2025-09-30", dict(Data=[row]))
        self.assertEqual(info["published"], "2025-10-27")
        for code, period in (("110022", "2025-06-30"), ("000001", "2025-09-30")):
            with self.assertRaises(ValueError):
                src.report(code, period, dict(Data=[row]))
        record = dict(BZDM="110022", FSRQ="2025-06-30", HYMC="制造业", ZJZBL="88.4")
        with self.assertRaises(ValueError):
            src.sectors("110022", "2025-09-30", dict(Data=dict(FundCode="110022",
                QuarterInfos=[dict(JZRQ="2025-09-30", HYPZInfo=[record])])))

    def test_cache_revisions_and_circuit_breaker(self):
        engine = engine_for("sqlite://")
        self.addCleanup(engine.dispose)
        warnings = []
        def read(fetch):
            return market.snapshot(engine, "daily_bars", "index:x", 10, fetch, warnings, "指数")[0]

        for t, value in [(100, 1), (101, 2), (111, 1), (122, 2)]:
            with patch("backend.market.time.time", return_value=t):
                self.assertEqual(read(lambda: {"2025-12-18": value})["2025-12-18"], 2 if t == 122 else 1)
        with engine.connect() as conn:
            self.assertEqual(conn.scalar(sa.select(sa.func.count()).select_from(fund_series)), 2)
        def offline():
            raise httpx.ReadTimeout("timeout")
        with patch("backend.market.time.time", return_value=150):
            for _ in range(3):
                self.assertEqual(read(offline)["2025-12-18"], 2)
            read(lambda: self.fail("source must pause"))
            self.assertIn("退避", warnings[-1])

    @patch("backend.market.funds.lookup", return_value=dict(market="场内 ETF"))
    @patch("backend.market.funds.sync", return_value=dict(profile={}, checked_at=1))
    @patch("backend.market.datetime")
    @patch("backend.market.quotes")
    @patch("backend.market.funds.latest")
    def test_only_same_session_premium(self, latest, snapshot, clock, *_):
        engine = engine_for("sqlite://")
        self.addCleanup(engine.dispose)
        clock.now.return_value = NOW
        bars = {DAYS[-1]: dict(close=4.078, adjusted=4.078, lots=1, amount=408)}
        snapshot.side_effect = [(bars, 1, "腾讯"), ({}, 1, "东方财富")] * 2
        latest.return_value = {DAYS[-1]: dict(unit="4.0694")}
        result = market.analyze(engine, "510300")
        self.assertAlmostEqual(result["premium"], (4.078 / 4.0694 - 1) * 100)
        latest.return_value = {DAYS[-2]: dict(unit="4.0694")}
        result = market.analyze(engine, "510300")
        self.assertEqual(result["lag"], 1)
        self.assertNotIn("premium", result)
