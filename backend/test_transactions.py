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

    def test_opening_correction_and_daily_return(self):
        code = "026448"
        with self.db.begin() as conn:
            conn.execute(base.funds.insert().values(base.STOCK | dict(code=code, name="样本混合A")))
            for day, unit in [("2026-12-16", "0.8826"), ("2026-12-17", "0.8758")]:
                conn.execute(base.fund_navs.insert().values(code=code, day=day, unit=unit,
                                                           fetched=1, source="trend"))
        path = self.send("opening", "443.76", "531.24", code=code, day="2026-12-16", channel="alipay")
        before = self.view()["positions"][0]
        self.assertEqual(before["profit"], "-142.59")
        original = before["lots"][0]["opening"]
        self.assertNotIn("before", original)
        edit = dict(day=original["day"], amount="502.91", shares="443.76", prior_realized="-61.97",
                    edit_revision=original["edit_revision"])
        self.assertEqual(self.client.put(path+"/opening", json=edit, headers=self.b).status_code, 404)
        self.assertEqual(self.client.put(path+"/opening", json=edit, headers=self.a).status_code, 200)
        self.assertEqual(self.client.put(path+"/opening", json=edit, headers=self.a).status_code, 409)
        book = self.view()
        pos = book["positions"][0]
        self.assertTrue(book["opening_edit_enabled"])
        self.assertEqual((pos["yesterday_day"], pos["yesterday"]), ("2026-12-17", "-3.02"))
        self.assertEqual((pos["value"], pos["profit"], pos["gain"]), ("388.65", "-114.26", "-22.72"))
        self.assertEqual((pos["realized"], pos["latest"]["total"]), ("-61.97", "-176.23"))
        self.assertEqual(book["earnings"][-1]["total"], "-176.23")
        self.assertEqual(book["earnings"][-1]["daily"], pos["yesterday"])
        self.assertIsNone(book["earnings"][0]["daily"])
        self.assertEqual(self.history()[0]["prior_realized"], "-61.97")
        self.assertNotEqual(before["revision"], pos["revision"])
        self.assertEqual(self.client.delete(path, headers=self.a).status_code, 200)
        self.assertEqual(self.view()["earnings"], [])

    def test_edit_replays_only_one_channel_and_refreshes_undo(self):
        self.add()
        path = self.send("opening", "100", "100", prior_realized="12.50", day="2026-12-15")
        self.assertEqual(self.client.put(path, json=self.body, headers=self.a).status_code, 200)
        edit = dict(day="2026-12-14", amount="160", shares="80", prior_realized="5.00",
                    edit_revision=self.history()[0]["edit_revision"])
        sale = self.send("sell", "40", "50", day="2026-12-16", confirmed="2026-12-16")
        def change(**fields):
            return self.client.put(path+"/opening", headers=self.a, json=edit | fields).status_code
        self.assertEqual(change(), 409)
        edit["edit_revision"] = self.history()[1]["edit_revision"]
        before = self.view()["positions"]
        self.assertEqual(change(day="2026-12-17"), 422)
        self.assertEqual(change(shares="39"), 422)
        self.assertEqual(change(channel="ttfund"), 422)
        self.assertEqual(before, self.view()["positions"])
        self.assertEqual(change(), 200)
        self.assertEqual(self.history()[0]["realized"], "-30.00")
        pos = self.view()["positions"][0]
        self.assertEqual(pos["cost"], "260.50")
        self.assertEqual(pos["realized"], "-25.00")
        self.assertEqual(pos["latest"]["total"], "-5.50")
        self.assertEqual(self.view()["earnings"][-1]["total"], "-5.50")
        self.assertEqual(self.client.delete(sale, headers=self.a).status_code, 200)
        pos = self.view()["positions"][0]
        self.assertEqual(pos["cost"], "340.50")
        self.assertEqual(pos["realized"], "5.00")
        self.assertEqual({lot["channel"]: lot["shares"] for lot in pos["lots"]},
                         {"other": "80", "ttfund": "100"})

    def test_prior_realized_only_in_opening_and_only_once(self):
        self.send("buy", "1", "1", expected=422, prior_realized="2")
        self.send("opening", "1", "1", expected=422, prior_realized="0.001")
        path = self.send("opening", "10", "15", prior_realized="-8", day="2026-12-15")
        self.assertEqual(self.client.put(path, json=self.body | {"prior_realized": "0"},
                                         headers=self.a).status_code, 409)
        self.send("dividend", amount="2", day="2026-12-16")
        book = self.view()
        pos = book["positions"][0]
        self.assertIsNone(pos["yesterday"])
        self.assertEqual(pos["latest"]["total"], "-1.00")
        self.assertEqual(book["earnings"][-1]["total"], "-1.00")
        self.send("sell", "10", "21", day="2026-12-17", confirmed="2026-12-17")
        self.assertEqual(self.view()["earnings"][-1]["total"], "0.00")

    def test_closed_opening_replay_after_split_and_reopening(self):
        path = self.send("opening", "10", "12", day="2026-12-14")
        self.send("split", "20", day="2026-12-15")
        self.send("sell", "20", "19", day="2026-12-16", confirmed="2026-12-16")
        self.send("opening", "5", "8", day="2026-12-17", prior_realized="1")
        edit = dict(day="2026-12-13", amount="13", shares="11", prior_realized="-2",
                    edit_revision=self.history()[-1]["edit_revision"])
        self.assertEqual(self.client.put(path+"/opening", json=edit, headers=self.a).status_code, 200)
        self.assertEqual(self.history()[1]["realized"], "6.00")
        book = self.view()
        pos = book["positions"][0]
        self.assertEqual((pos["cost"], pos["shares"]), ("8.00", "5"))
        self.assertEqual(pos["latest"]["total"], "7.00")
        self.assertEqual(book["earnings"][-1]["total"], "7.00")
        self.assertIsNone(pos["yesterday"])

    def test_bookkeeping_only_categories(self):
        from . import funds
        from fastapi import HTTPException
        codes = [("910001", "样本货币A", "货币型-普通货币"),
                 ("910002", "样本货币E", "货币型-普通货币"),
                 ("910003", "样本滚动持有短债C", "债券型-中短债"),
                 ("910004", "样本海外指数(QDII)C", "指数型-海外股票")]
        with self.db.begin() as conn:
            conn.execute(base.funds.insert(), [dict(code=c, name=n, kind=k, market="", initials="TEST")
                                               for c, n, k in codes])
            conn.execute(base.funds.insert().values(code="999999", name="样本海外ETF",
                kind="指数型-海外股票", market="", initials="TEST"))
        for code, name, kind in codes:
            with self.subTest(code=code):
                rows = self.client.get("/api/v1/funds?q=" + code, headers=self.a).json()["items"]
                self.assertTrue(rows[0]["ledger_only"])
                self.assertEqual(rows[0]["market"], "")
                with self.assertRaises(HTTPException):
                    funds.lookup(self.db, code)
                self.send("opening", "12.34", "99.01", code=code, channel="alipay", day="2026-12-15")
                self.send("opening", "12.34", "99.01", expected=422, code=code, channel="alipay", day="2026-12-15")
                pos = next(p for p in self.view()["positions"] if p["code"] == code)
                self.assertTrue(pos["nav_only" if code in ("910003", "910004") else "ledger_only"])
                self.assertEqual(pos["cost"], "99.01")
                self.assertNotIn("value", pos)
        self.assertFalse(self.view()["complete"])
        self.assertEqual(self.view(self.b)["positions"], [])
        self.send("opening", "1", "2", expected=422, code="999999", channel="alipay")
        self.send("opening", "1", "2", expected=422, code="910001", channel="broker")
        self.send("opening", "10", "9", code="910001", channel="tengan", day="2026-12-15")
        pos = next(p for p in self.view()["positions"] if p["code"] == "910001")
        self.assertEqual({lot["channel"] for lot in pos["lots"]}, {"tengan", "alipay"})
        self.assertEqual(pos["cost"], "108.01")

    def test_qdii_lag_gap_and_revision(self):
        from . import earnings, fund_source
        code = "016453"
        self.assertTrue(fund_source.qdii("样本(QDII)人民币", "QDII-普通股票"))
        for name in ("样本(QDII)美元C", "样本海外ETF", "样本LOF", "样本港币", "样本联接现汇", "样本现钞"):
            self.assertFalse(fund_source.qdii(name, "指数型-海外股票"))
        with self.db.begin() as conn:
            conn.execute(base.funds.insert().values(code=code, name="南方纳斯达克100指数发起(QDII)C",
                kind="指数型-海外股票", market="", initials="NF"))
            for day, price in [("2026-12-14", "2"), ("2026-12-15", "2.1"), ("2026-12-18", "3")]:
                conn.execute(base.fund_navs.insert().values(code=code, day=day, unit=price,
                                                           fetched=1, source="trend"))
        self.send("opening", "100", "180", code=code, day="2026-12-14")
        self.send("buy", "10", "21", code=code, day="2026-12-14", confirmed="2026-12-15")
        self.send("dividend", amount="1", code=code, day="2026-12-16")
        self.add()
        with base.patch.object(earnings.funds, "sync") as sync, base.patch.object(earnings.time, "sleep"):
            earnings.refresh(self.db)
            sync.assert_any_call(self.db, code)
            self.assertEqual(self.client.post(base.ROOT+"holdings/"+code+"/refresh", headers=self.a).status_code, 200)
            sync.assert_called_with(self.db, code)
        book = self.view()
        pos = book["positions"][0]
        self.assertTrue(pos["qdii"])
        self.assertIsNone(pos["quote"])
        self.assertEqual(pos["nav_result"], dict(day="2026-12-15", price="2.1", value="231.00",
                         from_day="2026-12-14", daily="10.00", total="30.00"))
        self.assertEqual(book["earnings"][-1]["partial_total"], "19.50")
        self.assertEqual(book["latest"], dict(value="431.00", profit="49.50", count=2))
        self.assertEqual(pos["latest"]["day"], "2026-12-15")
        self.assertEqual(book["earnings"][-1]["missing"], [code])
        self.assertFalse(book["complete"])
        with self.db.begin() as conn:
            conn.execute(base.fund_navs.insert().values(code="110022", day="2026-12-16", unit="1.9",
                                                       fetched=1, source="trend"))
        self.assertEqual(self.view()["earnings"][-1]["partial_daily"], "10.00")
        with self.db.begin() as conn:
            conn.execute(base.fund_navs.insert().values(code=code, day="2026-12-17", unit="2.2",
                                                       fetched=1, source="trend"))
        gap = self.view()["positions"][0]["nav_result"]
        self.assertEqual(gap["interval"], "12.00")
        self.assertNotIn("daily", gap)
        with self.db.begin() as conn:
            conn.execute(base.fund_navs.insert().values(code=code, day="2026-12-16", unit="2.15",
                                                       fetched=2, source="trend"))
            conn.execute(base.fund_navs.insert().values(code=code, day="2026-12-17", unit="2.21",
                                                       fetched=3, source="trend"))
        book = self.view()
        self.assertEqual(book["positions"][0]["nav_result"]["daily"], "6.60")
        self.assertEqual(book["earnings"][-1]["total"], "62.60")
        self.assertTrue(book["complete"])

    def test_position_removal_is_scoped_and_replay_safe(self):
        self.add()
        self.send("opening", "10", "15", channel="alipay")
        path = base.ROOT + "holdings/by-code/110022?revision="
        first = path + self.view()["positions"][0]["revision"]
        self.assertEqual(self.client.delete(first, headers=self.b).status_code, 200)
        self.assertEqual(len(self.view()["positions"][0]["lots"]), 2)
        self.send("dividend", amount="1", channel="alipay")
        self.assertEqual(self.client.delete(first, headers=self.a).status_code, 409)
        current = path + self.view()["positions"][0]["revision"]
        for _ in range(2):
            self.assertEqual(self.client.delete(current, headers=self.a).status_code, 200)
        self.assertEqual(self.view()["positions"], [])
        self.assertEqual(self.view()["earnings"], [])
        self.assertEqual([e["status"] for e in self.history()], ["archived", "archived"])
        self.send("opening", "11", "20", channel="alipay")
        self.assertEqual(self.client.delete(current, headers=self.a).status_code, 409)

    def test_short_bond_and_partial_prices(self):
        from . import earnings
        with self.db.begin() as conn:
            conn.execute(base.funds.insert().values(code="016160", name="样本滚动短债C",
                kind="债券型-中短债", market="", initials="Z"))
            for code, day, price in [("016160", "2026-12-15", "1.1"), ("016160", "2026-12-17", "1.3"),
                                     ("110022", "2026-12-15", "1.8"), ("110022", "2026-12-16", "1.9")]:
                conn.execute(base.fund_navs.insert().values(code=code, day=day, unit=price,
                                                           fetched=1, source="trend"))
        self.send("opening", "100", "100", code="016160", day="2026-12-15")
        self.add()
        with base.patch.object(earnings.funds, "sync") as sync, base.patch.object(earnings.time, "sleep"):
            earnings.refresh(self.db)
            sync.assert_any_call(self.db, "016160")
            result = self.client.post(base.ROOT+"holdings/016160/refresh", headers=self.a)
            self.assertEqual(result.status_code, 200)
            sync.assert_called_with(self.db, "016160")
        book = self.view()
        self.assertEqual(book["value"], "330.00")
        middle, end = book["earnings"][-2:]
        self.assertEqual(middle["missing"], ["016160"])
        self.assertEqual(middle["partial_total"], "9.50")
        self.assertEqual(middle["partial_daily"], "10.00")
        self.assertEqual(end["total"], "49.50")
        self.assertEqual(end["partial_daily"], "10.00")
        self.assertEqual(end["daily_missing"], ["016160"])
        self.assertIsNone(end["daily"])
        for point in (middle, end):
            self.assertCountEqual([f["daily"] for f in point["funds"]], [None, "10.00"])
            self.assertIn({"code": "016160", "name": "样本滚动短债C", "daily": None}, point["funds"])

    def test_daily_details_group_channels_and_drop_closed_funds(self):
        from decimal import Decimal
        from .earnings import replay
        def trade(code, action, day, shares, amount, channel):
            return dict(code=code, name=code, action=action, confirmed=day,
                        shares=shares, amount=amount, channel=channel)

        entries = [trade("A", "buy", "01", "10", "10", "one"),
                   trade("A", "buy", "01", "20", "20", "two"),
                   trade("B", "buy", "01", "10", "10", "one"),
                   trade("B", "sell", "02", "10", "8", "one")]
        quotes = {"A": {"01": Decimal("1"), "02": Decimal("1.1"), "03": Decimal("1.1")},
                  "B": {"01": Decimal("1")}}
        points = replay(entries, quotes, ["01", "02", "03"])
        self.assertEqual(points[1]["funds"], [dict(code="A", name="A", daily="3.00"),
                                              dict(code="B", name="B", daily="-2.00")])
        self.assertEqual(points[2]["funds"], [dict(code="A", name="A", daily="0.00")])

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
        self.assertEqual([p["funds"][0]["daily"] for p in points], [None, "24.00", "225.00"])
        self.assertEqual(points[-1]["funds"][0]["name"], self.view()["positions"][0]["name"])
        sale = self.send("sell", "225", "449", day="2026-12-17", confirmed="2026-12-17")
        self.assertEqual(self.view()["earnings"][-1]["total"], "368.00")
        self.assertEqual(self.view()["earnings"][-1]["funds"][0]["daily"], "224.00")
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
