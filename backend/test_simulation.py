import unittest
from datetime import timedelta
from unittest.mock import patch

from . import backtest, replay, simulation
from .database import engine_for, fund_watch, funds
from .test_replay import DAYS, ITEM, NOW, prices

OTC = dict(code="110022", market="场外基金", kind="股票型", name="样本股票")
TERMS = dict(code=OTC["code"], buy=[["小于100万元", "1.50% | 0.15%"]],
             sell=[["小于7天", "1.50%"], ["大于等于7天", "0.50%"]],
             fields={"首次购买": "10元", "申购状态": "开放申购", "赎回状态": "开放赎回",
                     "持仓上限": "无限额", "日累计申购限额": "无限额", "最小赎回份额": "1份",
                     "买入确认日": "T+1", "卖出确认日": "T+1"})


def sample():
    data = replay.frames(DAYS, prices(DAYS), {}, {}, True)[-10:]
    for i, row in enumerate(data):
        row["targets"]["trend"] = i == 0 or i >= 3
        row["index"] = 100 + i
    return data


def rules_for(row, terms=TERMS):
    stamp = int(replay.cutoff(row["day"], False).timestamp()) - 60
    return dict(terms=terms, recorded=stamp, checked=stamp)


class SimulationTest(unittest.TestCase):
    def test_next_open_full_lots_and_two_sided_costs(self):
        rows = sample()[:3]
        rows[1]["price"] = 2.15
        result = simulation.simulate(rows, "trend", ITEM)
        buy, sell = result["events"]
        self.assertEqual((buy["signal"], buy["day"]), (rows[0]["day"], rows[1]["day"]))
        self.assertEqual((buy["price"], buy["shares"]), (2, 4900))
        self.assertEqual(sell["day"], rows[2]["day"])
        self.assertEqual((result["fees"], result["friction"], result["turnover"]), (10, 7.84, 196))
        self.assertAlmostEqual(result["gain"], -.1784)
        self.assertAlmostEqual(result["drawdown"], (9982.16 / 10726.08 - 1) * 100)

    def test_no_trading_on_missing_volume_large_gap_or_late_decision(self):
        for key, value in (("lots", 0), ("lots", 1), ("open", 2.3), ("open", 1.75)):
            rows = sample()[:2]
            rows[1][key] = value
            self.assertEqual(simulation.simulate(rows, "hold", ITEM)["trades"], 0)
        rows = sample()[:2]
        rows[0]["recorded"] = replay.cutoff(rows[1]["day"], True).timestamp()
        self.assertEqual(simulation.simulate(rows, "hold", ITEM, {})["trades"], 0)

    def test_otc_known_cash_unknown_nav_confirmation_and_wait(self):
        rows = sample()
        rows[1]["price"] = 4
        result = simulation.simulate(rows, "trend", OTC)
        first, second, third = result["events"]
        self.assertEqual(first["shares"], 2496.26)
        self.assertEqual(first["fee"], 14.98)
        self.assertEqual(first["confirm"], rows[2]["day"])
        self.assertEqual(second["day"], rows[3]["day"])
        self.assertEqual(second["fee"], 74.89)
        self.assertEqual(third["day"], rows[6]["day"])
        self.assertEqual(result["skipped"], {"份额尚未确认": 1, "赎回款等待期": 2})

    def test_observed_otc_does_not_assume_open_or_use_future_fees(self):
        rows = sample()[:2]
        day = rows[-1]["day"]
        stamp = rules_for(rows[-1])
        def simulate(rules):
            return simulation.simulate(rows, "hold", OTC, rules)
        self.assertEqual(simulate({})["trades"], 0)
        self.assertEqual(simulate({day: dict(stamp, recorded=stamp["recorded"]+100)})["trades"], 0)
        self.assertEqual(simulate({day: dict(stamp, checked=stamp["checked"]-900)})["trades"], 0)
        for change in ({"申购状态": "暂停申购"}, {"日累计申购限额": "100元"}, {"买入确认日": "T+2"}):
            altered = dict(TERMS, fields=TERMS["fields"] | change)
            self.assertEqual(simulate({day: rules_for(rows[-1], altered)})["trades"], 0)
        self.assertEqual(simulate({day: stamp})["fees"], 147.78)

    def test_market_value_accounts_for_distributions_and_splits(self):
        rows = sample()[:4]
        rows[2].update(cash="0.1", price=1.9)
        rows[3].update(ratio="2", price=.95)
        result = simulation.simulate(rows, "hold", ITEM)
        self.assertEqual(result["curve"][1:], [result["curve"][1]] * 3)

    def test_ordered_segments_and_future_diagnostic_boundaries(self):
        rows = replay.frames(DAYS, prices(DAYS), {}, {}, True)
        runs = simulation.scenario(rows, ITEM)
        self.assertEqual([r["days"] for r in runs], [108, 36, 36])
        self.assertIsNone(runs[0]["index"])
        self.assertEqual(runs[0]["end"], runs[1]["start"])
        self.assertEqual(runs[1]["end"], runs[2]["start"])
        self.assertEqual(runs[2]["results"][2]["curve"][0], 0)
        self.assertIsNone(simulation.scenario(rows[:120], ITEM))
        rows = sample()
        self.assertEqual([x["count"] for x in simulation.diagnostics(rows)], [7, 3, 0])
        self.assertEqual(simulation.compare(rows, ITEM)["index"], (109/100-1)*100)

    @patch("backend.backtest.datetime")
    @patch("backend.market.load_series")
    def test_observation_resume_no_backfill_no_revisions(self, load, clock):
        db = engine_for("sqlite://")
        self.addCleanup(db.dispose)
        data = prices(DAYS)
        with db.begin() as conn:
            conn.execute(funds.insert().values(**ITEM, kind="指数型-股票", initials="ETF"))
            conn.execute(fund_watch.insert().values(email="example@test.invalid", code=ITEM["code"]))
        item = dict(ITEM, kind="指数型-股票")
        def setup(now, days):
            clock.now.return_value = now
            load.return_value = (item, days, {}, data, {}, {}, dict(source="样本", reference="对照",
                                 index_source="样本"), [])
        setup(NOW-timedelta(days=1), DAYS[:-1])
        backtest.capture_watch(db)
        backtest.capture_watch(db)
        self.assertEqual(load.call_count, 1)
        self.assertIsNone(backtest.report(db, ITEM["code"])["paper"])
        data[DAYS[-2]]["close"] = 3
        setup(NOW, DAYS)
        result = backtest.report(db, ITEM["code"])
        self.assertEqual(result["observations"], 2)
        self.assertEqual(result["paper"]["days"], 1)
        self.assertEqual(result["paper"]["results"][2]["trades"], 1)
        self.assertEqual(result["paper"]["results"][0]["trades"], 0)
