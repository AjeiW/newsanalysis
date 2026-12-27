import tempfile
import time
import unittest
from datetime import datetime
from pathlib import Path
from unittest.mock import patch
from uuid import uuid4

from fastapi.testclient import TestClient
from sqlalchemy import select

from . import holdings, replay, reviews
from .database import (engine_for, fund_navs, fund_series, fund_trade_rules, funds, source_state, fund_observations,
                       position_lots)
from .main import create_app
from .sources import BEIJING

NOW = datetime(2026, 12, 18, 14, 20, tzinfo=BEIJING)
STOCK = dict(code="110022", name="测试股票", market="场外基金", initials="GP", kind="股票型")
ETF = dict(code="510300", name="样本ETF", market="场内 ETF", initials="ETF", kind="指数型-股票")
LOT = dict(code="110022", version=0, bought="2026-12-14", confirmed="2026-12-15",
           shares="100", cost="180.50", channel="ttfund")
PLAN = dict(version=0, months=36, cash="1000", need="3000", due="2027-03-01", max_loss="20", max_weight="40")
TERMS = dict(code="110022", fields={"卖出确认日": "T+1", "赎回状态": "开放赎回", "最小赎回份额": "1份"},
             sell=[["小于7天", "1.50%"], ["大于等于7天", "0.5%"]])
ROOT = "/api/v1/me/"


class HoldingsTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.db = engine_for("sqlite:///" + (Path(tmp.name) / "test.db").as_posix())
        self.addCleanup(self.db.dispose)
        self.codes = {}
        self.client = TestClient(create_app(self.db, self.codes.__setitem__, jobs=False))
        self.a = self.login("a@example.org")
        self.b = self.login("b@example.org")
        self.path = ROOT + "holdings/" + str(uuid4())
        mock = patch("backend.holdings.datetime")
        mock.start().now.return_value = NOW
        self.addCleanup(mock.stop)
        with self.db.begin() as c:
            c.execute(source_state.insert().values(source="fund_catalog", last_ok=1, next_try=int(time.time())+6000))
            c.execute(funds.insert(), [STOCK, ETF])
            c.execute(fund_navs.insert().values(code=LOT["code"], day="2026-12-17", unit="2",
                                              fetched=1, source="trend"))
            c.execute(fund_trade_rules.insert().values(code=LOT["code"], terms=TERMS,
                                                      checked=int(NOW.timestamp()), fetched=1))

    def login(self, email):
        self.client.post("/api/v1/auth/code", json=dict(email=email))
        result = self.client.post("/api/v1/auth/login", json=dict(email=email,
            code=self.codes[email], installation=str(uuid4())))
        return {"Authorization": "Bearer " + result.json()["token"]}

    def add(self, **fields):
        response = self.client.put(ROOT + "holdings/" + str(uuid4()), json=LOT | fields, headers=self.a)
        self.assertEqual(response.status_code, 200, response.text)

    def view(self, user=None):
        return self.client.get(ROOT+"holdings", headers=user or self.a).json()

    def test_isolation_optimistic_edit_and_delete(self):
        self.assertEqual(self.client.get(ROOT+"holdings").status_code, 401)
        self.assertEqual(self.client.put(self.path, json=LOT, headers=self.a).status_code, 200)
        self.assertEqual(self.client.put(self.path, json=LOT, headers=self.a).status_code, 409)
        self.assertFalse(self.view(self.b)["positions"])
        update = LOT | dict(cost="130", version=1)
        self.assertEqual(self.client.put(self.path, json=update, headers=self.b).status_code, 409)
        self.assertEqual(self.client.delete(self.path+"?version=1", headers=self.b).status_code, 409)
        self.assertEqual(self.client.put(self.path, json=update, headers=self.a).status_code, 200)
        self.assertEqual(self.view()["cost"], "130.00")
        self.assertEqual(self.client.delete(self.path+"?version=1", headers=self.a).status_code, 409)
        self.assertEqual(self.client.delete(self.path+"?version=2", headers=self.a).status_code, 200)
        with self.db.connect() as c:
            self.assertIsNone(c.scalar(select(position_lots.c.id)))

    def test_alipay_lot_without_channel_terms(self):
        self.add(channel="alipay")
        pos = self.view()["positions"][0]
        self.assertNotIn("fee", pos)
        self.assertEqual(pos["lots"][0]["fee_note"], "支付宝赎回费率待核实")

    def test_lots_fee_boundaries_and_stale_rules(self):
        self.add()
        self.add(confirmed="2026-12-14", cost="150", shares="50")
        pos = self.view()["positions"][0]
        self.assertEqual((pos["profit"], pos["fee"]), ("-30.50", "3.50"))
        self.assertEqual(sorted(x["held_days"] for x in pos["lots"]), [6, 7])
        with self.db.begin() as c:
            c.execute(fund_trade_rules.update().values(checked=int(NOW.timestamp())-900))
        self.assertNotIn("fee", self.view()["positions"][0])

    def test_other_channel_and_missing_price_block_aggregate(self):
        self.add(channel="other")
        self.add(code="510300", channel="broker", confirmed=None)
        self.assertNotIn("value", self.view())
        self.assertFalse(any("weight" in p for p in self.view()["positions"]))
        with self.db.begin() as c:
            c.execute(fund_series.insert().values(resource="tx:etf:1.510300", checked=1, fetched=1,
                payload={"2026-12-17": dict(close=4, adjusted=2, lots=1, amount=None)}))
        data = self.view()
        self.assertEqual(data["value"], "600.00")
        self.assertEqual(data["positions"][1]["weight"], "66.67")
        self.assertNotIn("fee", data["positions"][0])

    def test_plan_account_limits(self):
        self.add()
        self.assertEqual(self.client.put(ROOT+"risk-plan", json=PLAN, headers=self.a).status_code, 200)
        self.assertEqual(self.view()["gap"], "2000.00")
        self.assertTrue(self.view()["positions"][0]["over"])
        self.assertIsNone(self.view(self.b)["plan"])
        for invalid in (dict(due=None), dict(months=0), dict(max_loss=101), dict(cash=-1)):
            self.assertEqual(self.client.put(ROOT+"risk-plan", json=PLAN|invalid, headers=self.b).status_code, 422)

    def test_invalid_lots(self):
        for bad in (dict(shares=0), dict(cost=-1), dict(cost="NaN"), dict(shares="0.00001"),
                    dict(bought="2027-12-30"), dict(confirmed=None), dict(confirmed="2026-11-01"),
                    dict(channel="broker"), dict(code="510300", channel="broker", confirmed=None, shares="1.1")):
            self.assertEqual(self.client.put(self.path, json=LOT|bad, headers=self.a).status_code, 422)

    @patch("backend.reviews.refresh", return_value=None)
    def test_archived_decision_is_immutable_and_private(self, refresh):
        self.add()
        self.client.put(ROOT+"risk-plan", json=PLAN, headers=self.a)
        result = self.client.post(ROOT+"reviews/110022", headers=self.a)
        self.assertEqual(result.status_code, 200, result.text[:200])
        review = result.json()
        self.assertEqual(review["action"], "暂无法判断买卖方向")
        self.assertIn("缺口", review["risks"][0])
        self.assertTrue(any("超过个人上限" in r for r in review["risks"]))
        self.assertTrue(any("120.00 元" in r for r in review["reasons"]))
        self.assertGreater(review["expires"], review["created"])
        target = ROOT+"reviews/"+review["id"]
        self.assertEqual(self.client.get(target, headers=self.b).status_code, 404)
        self.assertEqual(self.client.delete(target, headers=self.b).status_code, 404)
        self.assertFalse(self.client.get(ROOT+"reviews", headers=self.b).json()["items"])
        self.add()
        self.assertEqual(self.client.get(target, headers=self.a).json(), review)
        self.assertEqual(self.client.delete(target, headers=self.a).status_code, 200)
        self.assertEqual(self.client.get(target, headers=self.a).status_code, 404)

    def test_unowned_code_cannot_trigger_refresh(self):
        self.add()
        for path in ("reviews/110022", "holdings/110022/refresh"):
            self.assertEqual(self.client.post(ROOT+path).status_code, 401)
            self.assertEqual(self.client.post(ROOT+path, headers=self.b).status_code, 404)

    def test_overlap_only_same_quarter_and_aligned_returns(self):
        book = dict(complete=True, value="100", expected="2026-12-17", generated=int(NOW.timestamp()),
                    positions=[dict(code=c, etf=False, value=v) for c, v in
                               (("000001", "50"), ("110022", "30"), ("000002", "20"))])
        with self.db.begin() as conn:
            for i, pos in enumerate(book["positions"]):
                code = pos["code"]
                period = "2026-06-30" if i == 2 else "2026-09-30"
                filing = dict(period=period, published="2026-10-27",
                              stocks=[dict(code="600519", name="样本股份", weight=2)])
                for key, data in (("holdings:"+code, filing),
                                  (f"sectors:{code}:{period}", [dict(name="制造业", weight=50)])):
                    conn.execute(fund_series.insert().values(resource=key, fetched=1, checked=1, payload=data))
                points = [dict(day=str(j + int(i==2)), factor=1+.01*(j%2)) for j in range(61)]
                conn.execute(fund_observations.insert().values(code=code, day=book["expected"], kind="close",
                    version=replay.VERSION, recorded=1, payload=dict(inputs=points)))
            result = reviews.exposure(conn, book, "000001")
        self.assertEqual(result["coverage"], "80.00")
        self.assertEqual(result["industries"][0]["weight"], "40.00")
        self.assertEqual(result["overlap"][0]["funds"], ["000001", "110022"])
        self.assertEqual(result["correlations"], [dict(code="110022", value=1.0)])
