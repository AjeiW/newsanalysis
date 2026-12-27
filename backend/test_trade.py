import unittest
from datetime import datetime, timedelta
from decimal import Decimal
from unittest.mock import patch

import httpx
import sqlalchemy as sa

from .backtest import supported
from .database import engine_for, fund_trade_rules
from .fund_source import market, trade_terms
from .funds import trade_snapshot
from .trade import BEIJING, TradeInput, UNKNOWN, advance, evaluate, purchase_fee, tier

FRIDAY = datetime(2026, 12, 18, 14, 59, 59, tzinfo=BEIJING)
FUND = dict(code="000001", name="样本混合A", market="场外基金")
ETF = dict(code="510300", name="样本ETF", market="场内 ETF", kind="指数型-股票")
HTML = """<title>样本(000001)基金费率</title>
<table><tr><td class="th">申购状态</td><td>限大额</td><td>赎回状态</td><td>开放赎回</td></tr>
<tr><td>首次购买</td><td>10元</td><td>追加购买</td><td>1元</td></tr>
<tr><td>持仓上限</td><td>无限额</td><td>日累计申购限额</td><td>100.00万元</td></tr>
<tr><td>最小赎回份额</td><td>1份</td><td>部分赎回最低保留份额</td><td>1份</td></tr>
<tr><td>买入确认日</td><td>T+2</td><td>卖出确认日</td><td>T+1</td></tr></table>
<label>申购费率</label><table><tr><td>小于100万元</td><td>1.50% | 0.15%</td></tr>
<tr><td>大于等于100万元</td><td>每笔1000元</td></tr></table>
<label>赎回费率</label><table><tr><td>小于7天</td><td>1.50%</td></tr>
<tr><td>大于等于7天</td><td>0.50%</td></tr></table>"""


def otc(now=FRIDAY, side="buy", text=HTML, age=0, **values):
    snapshot = dict(terms=trade_terms(FUND["code"], text), checked=now.timestamp() - age)
    return evaluate(FUND, TradeInput(channel="ttfund", side=side, **values), now, snapshot,
                    dict(unit="1.20", day="2026-12-17"))


class TradeTest(unittest.TestCase):
    def test_hugangshen_directory_and_trading_calendar(self):
        kind = "混合型-偏股"
        self.assertFalse(market("沪港深ETF", "指数型-股票"))
        self.assertFalse(market("沪港深混合LOF", kind))
        for code, name, verified in [
            ("026448", "大摩沪港深科技混合A", True), ("026449", "大摩沪港深科技混合C", True),
            ("026448", "其他沪港深混合A", False), ("000001", "大摩沪港深科技混合A", False),
            ("026449", "大摩沪港深科技混合一年持有C", False),
        ]:
            with self.subTest(code=code, name=name):
                item = dict(code=code, name=name, kind=kind, market=market(name, kind))
                self.assertEqual(item["market"], "场外基金")
                self.assertEqual(supported(item), verified)
                terms = trade_terms(code, HTML.replace("(000001)", f"({code})"))
                order = TradeInput(channel="ttfund", side="buy", amount=100, used=0)
                result = evaluate(item, order, FRIDAY, dict(terms=terms, checked=FRIDAY.timestamp()))
                self.assertEqual("预计确认" in result["facts"], verified)

    def test_cutoff_weekend_holiday_and_unverified_calendar(self):
        detail = otc(amount=10000, used=0)
        self.assertEqual(detail["status"], "conditional")
        self.assertEqual(detail["expires"], int(FRIDAY.timestamp()) + 1)
        self.assertIn("2026-12-22", detail["facts"]["预计确认"])
        late = otc(now=FRIDAY + timedelta(seconds=1), amount=100, used=0)
        self.assertEqual(late["status"], "unknown")
        self.assertEqual(late["facts"]["若受理 · T 日"], "2026-12-21")
        self.assertIn("2026-12-23", late["facts"]["预计确认"])
        self.assertEqual(str(advance(FRIDAY.replace(month=9, day=30).date(), 1)), "2026-10-08")
        self.assertEqual(str(advance(FRIDAY.replace(month=2, day=13).date(), 1)), "2026-02-24")
        self.assertEqual(str(advance(FRIDAY.replace(day=31).date(), 1)), "2027-01-04")
        self.assertEqual(str(advance(datetime(2027, 2, 4).date(), 1)), "2027-02-15")
        future = otc(now=FRIDAY.replace(year=2028), amount=10, used=0)
        self.assertNotIn("预计确认", future["facts"])
        self.assertEqual(future["status"], "unknown")

    def test_daily_cap_first_order_and_fee_boundaries(self):
        self.assertEqual(otc(amount=9, used=0)["status"], "blocked")
        self.assertEqual(otc(amount=9, additional=True, used=0)["status"], "conditional")
        self.assertEqual(otc(amount=2000, used=998001)["status"], "blocked")
        self.assertEqual(otc(amount=2000)["status"], "unknown")
        self.assertEqual(otc(amount=1000000, used=0)["facts"]["申购费试算"], "1000.00 元")
        self.assertIn("14.98 元", otc(amount=10000, used=0)["facts"]["申购费试算"])
        self.assertIsNone(purchase_fee("费率另议", Decimal(1)))

    def test_redemption_availability_and_holding_days(self):
        self.assertEqual(otc(side="sell", shares=12, available=11, days=7)["status"], "blocked")
        self.assertEqual(otc(side="sell", shares=10, available=10.5, days=7)["status"], "blocked")
        for days, fee in [(6, "1.80 元"), (7, "0.60 元")]:
            sale = otc(side="sell", shares=100, available=100, days=days)
            self.assertEqual(sale["facts"]["赎回费试算"], fee)
        self.assertIsNone(tier([["小于1年", "1.2%"]], 100, "天"))
        self.assertIsNone(tier([["小于10天", "1%"], ["大于5天", "0%"]], 6, "天"))
        self.assertEqual(otc(side="sell", shares=3)["facts"]["赎回费试算"], UNKNOWN)

    def test_alipay_does_not_inherit_ttfund_rules(self):
        snapshot = dict(terms=trade_terms(FUND["code"], HTML), checked=FRIDAY.timestamp())
        for side in ("buy", "sell"):
            result = evaluate(FUND, TradeInput(channel="alipay", side=side), FRIDAY, snapshot)
            self.assertEqual(result["status"], "unknown")
            self.assertEqual(set(result["facts"]), {"交易渠道", "核对时间"})
            self.assertIn("支付宝", result["facts"]["交易渠道"])

    def test_stale_suspended_and_other_channels(self):
        self.assertEqual(otc(age=900, amount=100, used=0)["status"], "unknown")
        closed = otc(text=HTML.replace("限大额", "暂停申购"), amount=50, used=0)
        self.assertEqual(closed["status"], "blocked")
        self.assertNotIn("预计确认", closed["facts"])
        other = evaluate(FUND, TradeInput(channel="other", side="buy", amount=100), FRIDAY)
        self.assertEqual(other["status"], "unknown")
        self.assertNotIn("申购费率", other["facts"])
        sale = evaluate(FUND, TradeInput(channel="other", side="sell"), FRIDAY)
        self.assertEqual(len(sale["reasons"]), 1)
        with self.assertRaises(ValueError):
            trade_terms("110022", HTML)
        with self.assertRaises(ValueError):
            trade_terms("000001", HTML.replace("申购状态", "缺失"))

    def test_etf_session_lots_and_commission(self):
        def order(now, shares, side="buy"):
            return evaluate(ETF, TradeInput(channel="broker", side=side, shares=shares, available=250,
                            price="4.123", commission="2.5", minimum=5), now)
        self.assertEqual(order(FRIDAY, 101)["status"], "blocked")
        self.assertEqual(order(FRIDAY, 100)["facts"]["券商佣金试算"], "5.00 元")
        self.assertEqual(order(FRIDAY, 100)["facts"]["竞价阶段"], "收盘集合竞价")
        self.assertEqual(order(FRIDAY, 250, "sell")["status"], "unknown")
        self.assertEqual(order(FRIDAY, 51, "sell")["status"], "blocked")
        self.assertEqual(order(FRIDAY.replace(hour=12), 100)["status"], "blocked")
        self.assertEqual(order(FRIDAY + timedelta(days=1), 100)["status"], "blocked")
        self.assertIn("盘后固定价格", order(FRIDAY.replace(hour=15, minute=8), 100)["facts"])

    @patch("backend.funds.httpx.Client")
    def test_cached_rules_must_still_be_valid_at_paper_order_time(self, client):
        db = engine_for("sqlite://")
        self.addCleanup(db.dispose)
        get = client.return_value.__enter__.return_value.get
        get.return_value.raise_for_status.return_value.text = HTML
        now = FRIDAY.replace(hour=14, minute=38, second=0).timestamp()
        with patch("backend.funds.time.time", return_value=now) as clock:
            trade_snapshot(db, "000001")
            clock.return_value += 300
            trade_snapshot(db, "000001", valid_at=now + 17*60)
            self.assertEqual(get.call_count, 2)

    @patch("backend.funds.httpx.Client")
    def test_snapshot_history_and_offline_degradation(self, client):
        db = engine_for("sqlite://")
        self.addCleanup(db.dispose)
        get = client.return_value.__enter__.return_value.get
        response = get.return_value.raise_for_status.return_value
        response.text = HTML
        with patch("backend.funds.time.time", return_value=FRIDAY.timestamp()) as clock:
            for interval in (0, 10, 900):
                clock.return_value = FRIDAY.timestamp() + interval
                trade_snapshot(db, "000001")
            self.assertEqual(get.call_count, 2)
            with db.connect() as conn:
                self.assertEqual(conn.scalar(sa.select(sa.func.count()).select_from(fund_trade_rules)), 1)
            clock.return_value += 901
            response.text = HTML.replace("限大额", "暂停申购")
            saved = trade_snapshot(db, "000001")
            self.assertEqual(saved["terms"]["fields"]["申购状态"], "暂停申购")
            clock.return_value += 901
            get.side_effect = httpx.ReadTimeout("timed out")
            with self.assertLogs("brief", level="WARNING"):
                self.assertEqual(trade_snapshot(db, "000001")["checked"], saved["checked"])
            self.assertIsNone(trade_snapshot(db, "110022"))
            self.assertEqual(get.call_count, 4)
            with db.connect() as conn:
                self.assertEqual(conn.scalar(sa.select(sa.func.count()).select_from(fund_trade_rules)), 2)
