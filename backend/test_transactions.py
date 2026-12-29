from uuid import uuid4

from . import test_holdings as base


class TransactionsTest(base.unittest.TestCase):
    setUp = base.HoldingsTest.setUp
    login = base.HoldingsTest.login
    add = base.HoldingsTest.add
    view = base.HoldingsTest.view

    def send(self, action, shares="0", amount="0", expected=200, **fields):
        self.url = base.ROOT + "transactions/" + str(uuid4())
        self.body = dict(action=action, code="110022", channel="other", day="2026-01-06",
                         shares=shares, amount=amount)
        if action in ("buy", "sell"):
            self.body["confirmed"] = "2026-01-07"
        self.body.update(fields)
        r = self.client.put(self.url, json=self.body, headers=self.a)
        self.assertEqual(r.status_code, expected, r.text)
        return self.url

    def history(self, user=None):
        return self.client.get(base.ROOT+"transactions", headers=user or self.a).json()["items"]

    def test_refresh_without_watch(self):
        from . import earnings
        self.add()
        with base.patch.object(earnings.funds, "sync") as sync, base.patch.object(earnings.time, "sleep"):
            earnings.refresh(self.db)
            sync.assert_called_once_with(self.db, "110022")

    def test_earnings(self):
        self.send("opening", "100", "80", day="2026-12-15")
        self.send("dividend", amount="2", day="2026-12-16")
        self.send("reinvest", "10", day="2026-12-16")
        self.send("split", "220", day="2026-12-16")
        self.send("buy", "10", "11", day="2026-12-16", confirmed="2026-12-16")
        self.send("sell", "5", "8", fee="1", day="2026-12-16", confirmed="2026-12-16", order="oldest")
        self.assertIsNone(self.view()["earnings"][-1]["daily"])
        with self.db.begin() as conn:
            for day, price in [("2026-12-15", "2"), ("2026-12-16", "1")]:
                conn.execute(base.fund_navs.insert().values(code="110022", day=day, unit=price,
                                                           fetched=1, source="trend"))
        points = self.view()["earnings"]
        self.assertEqual([(p["daily"], p["total"]) for p in points],
                         [(None, "120.00"), ("24.00", "144.00"), ("225.00", "369.00")])
        self.assertEqual(self.view(self.b)["earnings"], [])
        sale = self.send("sell", "225", "449", day="2026-12-17", confirmed="2026-12-17")
        self.assertEqual(self.view()["earnings"][-1]["total"], "368.00")
        self.assertEqual(self.client.delete(sale, headers=self.a).status_code, 200)
        self.assertEqual(self.view()["earnings"], points)

    def test_alipay_isolated_sale_and_undo(self):
        self.send("buy", "100", "120", channel="other")
        self.send("buy", "50", "60", channel="ttfund")
        self.send("buy", "20", "30", channel="alipay")
        self.send("sell", "21", "35", 422, channel="alipay")
        sale = self.send("sell", "10", "18", channel="alipay")
        self.assertEqual(self.history()[0]["channel"], "alipay")
        self.assertEqual(self.history()[0]["realized"], "3.00")
        lots = self.view()["positions"][0]["lots"]
        self.assertEqual({lot["channel"]: float(lot["shares"]) for lot in lots},
                         {"other": 100, "ttfund": 50, "alipay": 10})
        self.assertEqual(self.view()["cost"], "195.00")
        self.assertEqual(self.client.delete(sale, headers=self.a).status_code, 200)
        self.assertEqual(self.view()["cost"], "210.00")
        self.send("buy", "10", "10", 422, code="510300", channel="alipay")

    def test_sale(self):
        first = self.send("buy", "100", "120")
        self.client.put(first, json=self.body, headers=self.a)
        self.send("buy", "50", "90", day="2026-01-08", confirmed="2026-01-09")
        fields = dict(day="2026-01-12", confirmed="2026-01-13")
        self.send("sell", "151", "160", 422, **fields)
        self.send("sell", "110", "160", 422, **fields)
        sale = self.send("sell", "110", "160", order="oldest", fee="2", **fields)
        self.assertEqual(self.view()["cost"], "72.00")
        self.assertEqual(self.history()[0]["realized"], "22.00")
        self.assertEqual(self.history(self.b), [])
        self.assertEqual(self.client.delete(sale, headers=self.b).status_code, 404)
        self.assertEqual(self.client.delete(first, headers=self.a).status_code, 409)
        self.assertEqual(self.client.delete(sale, headers=self.a).status_code, 200)
        self.assertEqual(self.view()["cost"], "210.00")

    def test_adjustments(self):
        self.send("opening", "100", "80")
        self.send("opening", "100", "80", 422)
        self.send("dividend", amount="2")
        self.send("reinvest", "10")
        self.send("split", "220")
        self.send("sell", "10", status="cancelled")
        self.send("buy", "10", status="failed")
        self.assertEqual(float(self.view()["positions"][0]["shares"]), 220)
        self.assertEqual(self.view()["cost"], "80.00")
        self.send("sell", "220", "100")
        self.assertEqual(self.view()["positions"], [])
        self.assertEqual(self.history()[0]["realized"], "20.00")

    def test_legacy_balance(self):
        self.assertTrue(self.view()["transactions_enabled"])
        self.add()
        self.send("sell", "50", "90", channel="ttfund", day="2026-12-16", confirmed="2026-12-17")
        self.assertEqual(self.view()["cost"], "90.25")
        self.assertEqual(self.client.put(self.path, json=base.LOT, headers=self.a).status_code, 409)
