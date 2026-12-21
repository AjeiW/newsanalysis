import unittest
from datetime import datetime, timedelta

from . import market, replay
from .database import engine_for
from .sources import BEIJING

NOW = datetime(2026, 12, 18, 17, tzinfo=BEIJING)
DAYS = market.sessions(NOW)
ITEM = dict(code="510300", market="场内 ETF", name="样本ETF")


def prices(days, value=2):
    return {d: dict(open=value, close=value, high=value+.1, low=value-.1, lots=200,
                    adjusted=123.45) for d in days}


class ReplayTest(unittest.TestCase):
    def setUp(self):
        self.db = engine_for("sqlite://")
        self.addCleanup(self.db.dispose)

    def test_prefix_does_not_depend_on_later_prices_or_adjustments(self):
        data = prices(DAYS)
        data[DAYS[-11]]["close"] = 2.1
        original = replay.frames(DAYS[:-10], data, {}, {}, True)
        for d in DAYS[-10:]:
            data[d]["close"] = 0.3
        for bar in data.values():
            bar["adjusted"] = 45
        changed = replay.frames(DAYS, data, {DAYS[-4]: {"cash": "0.15"}}, {}, True)
        self.assertEqual(original, changed[:-10])
        self.assertTrue(original[-1]["targets"]["trend"])

    def test_revision_and_backfill_cannot_rewrite_observation(self):
        series = replay.frames(DAYS, prices(DAYS), {}, {}, True)
        self.assertTrue(replay.freeze(self.db, ITEM, series, {}, NOW))
        series[-1]["price"] = 7
        self.assertFalse(replay.freeze(self.db, ITEM, series, {}, NOW + timedelta(hours=2)))
        self.assertFalse(replay.freeze(self.db, ITEM, series[:-1], {}, NOW))
        def read(t):
            return replay.recorded(self.db, "510300", DAYS[-1], t)["close"]
        self.assertFalse(read(NOW.timestamp()-1))
        self.assertEqual(read(NOW.timestamp())[DAYS[-1]]["price"], 2)
        self.assertEqual(len(read(NOW.timestamp()+9000)), 1)
        self.assertEqual(len(read(NOW.timestamp())[DAYS[-1]]["inputs"]), 61)

    def test_rule_must_be_captured_before_the_cutoff(self):
        at = replay.cutoff(DAYS[-1], False)
        self.assertFalse(replay.save(self.db, "110022", DAYS[-1], "rules",
            dict(terms=dict(code="110022"), checked=int(at.timestamp()) - 990), at - timedelta(minutes=10)))
        for delta, valid in [(1, False), (0, False), (-1200, False), (-90, True)]:
            t = at + timedelta(seconds=delta)
            self.assertEqual(replay.save(self.db, "110022", DAYS[-1], "rules",
                dict(terms=dict(code="110022"), checked=int(t.timestamp())), t), valid)

    def test_gap_and_corporate_actions(self):
        data = prices(DAYS)
        data[DAYS[-2]]["close"] = 1
        data[DAYS[-1]]["close"] = .9
        events = {DAYS[-2]: {"ratio": "2"}, DAYS[-1]: {"cash": ".1"}}
        series = replay.frames(DAYS, data, events, {}, True)
        self.assertEqual(series[-1]["momentum"], 0)
        del data[DAYS[-60]]
        self.assertNotIn("targets", replay.frames(DAYS, data, events, {}, True)[-1])
        self.assertEqual(replay.contiguous(DAYS, {DAYS[-3]: 1, DAYS[-1]: 2}), [2])
