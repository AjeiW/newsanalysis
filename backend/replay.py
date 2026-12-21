"""Immutable point-in-time research observations, separate from backfilled prices."""
from datetime import datetime
from decimal import Decimal
from statistics import mean

import sqlalchemy as sa

from . import market, trade
from .database import fund_observations as observations, insert_once
from .sources import BEIJING

VERSION = "daily-v1"
STRATEGIES = {"trend": "双均线 20/60", "momentum": "20 日动量", "hold": "买入持有"}


def cutoff(day, etf):
    stamp = day + ("T09:15" if etf else "T14:55")
    return datetime.fromisoformat(stamp).replace(tzinfo=BEIJING)


def save(engine, code, day, kind, payload, now):
    # Duplicate reads and restarts must never revise an already observed decision.
    now = now.astimezone(BEIJING)
    if kind == "close":
        days = market.sessions(now)
        if not days or day != days[-1] or payload["day"] != day or not payload["targets"]:
            return False
    elif kind == "rules":
        if (day != str(now.date()) or not trade.trading_day(now.date()) or
                not 0 < (cutoff(day, False) - now).total_seconds() <= 900 or
                not payload["checked"] <= now.timestamp() or
                not 0 < cutoff(day, False).timestamp() - payload["checked"] < 900 or
                payload["terms"]["code"] != code):
            return False
    else:
        raise ValueError("未知观察类型")
    with engine.begin() as conn:
        return bool(insert_once(conn, observations, dict(code=code, day=day, kind=kind, version=VERSION,
            recorded=int(now.timestamp()), payload=payload)))


def recorded(engine, code, end, asof):
    """Select only rows that had actually been recorded as of the replay boundary."""
    query = sa.select(observations).where(
        observations.c.code == code, observations.c.day <= end, observations.c.version == VERSION,
        observations.c.recorded <= asof).order_by(observations.c.day)
    result = {"rules": {}, "close": {}}
    with engine.connect() as conn:
        for row in conn.execute(query).mappings():
            result[row["kind"]][row["day"]] = dict(row["payload"], recorded=row["recorded"])
    return result


def signal(window):
    # Forward chain from raw prices. An event on day t cannot rebase an earlier signal.
    wealth = [1.0]
    for bar in window[1:]:
        wealth.append(wealth[-1] * bar["factor"])
    short = mean(wealth[-20:])
    long = mean(wealth[-60:])
    momentum = wealth[-1] / wealth[-21] - 1
    return dict(targets=dict(trend=short > long, momentum=momentum > 0, hold=True),
                spread=(short / long - 1) * 100, momentum=momentum * 100)


def frames(days, prices, events, index, etf):
    """Today's historical scenario. No historical publication timestamps are inferred."""
    result = []
    for day in days:
        quote = prices.get(day)
        if not quote:
            result.clear()
            continue
        event = events.get(day, {})
        price = quote["close"] if etf else float(quote["unit"])
        row = dict(day=day, price=price, index=index.get(day), cash=event.get("cash", "0"),
                   ratio=event.get("ratio", "1"), factor=1.0)
        if etf:
            row.update(open=quote["open"], lots=quote["lots"])
        if result:
            prev = result[-1]
            try:
                if any(prev["day"] < d < day for d in events):
                    raise ValueError("权益事件日期缺口")
                if etf:
                    row["factor"] = float((Decimal(str(price)) * Decimal(row["ratio"]) +
                                           Decimal(row["cash"])) / Decimal(str(prev["price"])))
                else:
                    row["factor"] = market.nav_factor(prices[prev["day"]], quote, event)
            except ValueError:
                result.clear()
        result.append(row)
        if len(result) >= 61:
            row.update(signal(result[-61:]))
    return result


def freeze(engine, item, series, meta, now):
    """Only today's most recent eligible observation can enter the paper ledger."""
    if len(series) < 61 or not series[-1].get("targets"):
        return False
    if item["market"] == "场内 ETF" and not series[-1]["lots"]:
        return False
    fields = ("day", "price", "cash", "ratio", "factor")
    inputs = [{k: point[k] for k in fields} for point in series[-61:]]
    data = dict(series[-1], inputs=inputs, name=item["name"], **meta)
    return save(engine, item["code"], data["day"], "close", data, now)


def contiguous(days, saved):
    """Return the last uninterrupted run. Do not bridge a missing observation."""
    run = []
    for d in days:
        if d not in saved:
            run.clear()
        else:
            run.append(saved[d])
    return run
