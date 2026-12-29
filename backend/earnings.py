"""Personal profit from confirmed cash flows and unadjusted closing prices."""
import asyncio
import logging
import time
from collections import defaultdict
from datetime import datetime
from decimal import Decimal as D

import httpx
import sqlalchemy as sa

from . import funds, market
from .database import funds as directory, position_lots, position_events
from .holdings import cached, money
from .sources import BEIJING

logger = logging.getLogger("brief")


def timeline(rows, events):
    # A sold legacy lot may only survive in the first undo snapshot.
    originals = {}
    for event in events:
        for key, lot in event["before"].items():
            originals.setdefault(key, lot)
    for lot in rows:
        originals.setdefault(lot["id"], lot)
    created = {event["id"] for event in events}
    entries = list(events)
    for key, lot in originals.items():
        if key not in created:
            entries.append(dict(lot, day=lot["bought"], action="buy", amount=lot["cost"]))
    return sorted(entries, key=lambda e: e["confirmed"] or e["day"])


def prices(conn, code, etf, start):
    if not etf:
        return {day: D(row["unit"]) for day, row in funds.latest(conn, code, start).items()}
    symbol = ("1." if code.startswith("5") else "0.") + code
    snapshots = [cached(conn, prefix + symbol) for prefix in ("etf:", "tx:etf:")]
    result = {}
    for snapshot in sorted(filter(None, snapshots), key=lambda s: s["checked"]):
        for day, bar in snapshot["payload"].items():
            if day >= start and bar["lots"] and bar["amount"] != 0:
                result[day] = D(str(bar["close"]))
    return result


def history(conn, rows, events, days):
    entries = timeline(rows, events)
    if not entries or not days:
        return []
    markets = {e["code"]: e["channel"] == "broker" for e in entries}
    quotes = {code: prices(conn, code, etf, days[0]) for code, etf in markets.items()}
    shares = defaultdict(D)
    cash = D(0)
    previous = D(0)
    points = []
    index = 0
    for day in days:
        opening = False
        while index < len(entries):
            item = entries[index]
            effective = item["confirmed"] or item["day"]
            if effective > day:
                break
            index += 1
            code = item["code"]
            action = item["action"]
            quantity = D(item["shares"])
            if action == "split":
                quantity -= sum(D(lot["shares"]) for lot in item["before"].values())
            shares[code] += -quantity if action == "sell" else quantity
            if action in ("opening", "buy"):
                cash -= D(item["amount"])
                opening = opening or action == "opening"
            elif action in ("sell", "dividend"):
                cash += D(item["amount"])  # Net sale proceeds already exclude fees.
            if effective < days[0]:
                previous = None
        if not index:
            continue
        missing = [code for code, count in shares.items() if count and day not in quotes[code]]
        total = daily = None
        if not missing:
            value = sum(count * quotes[code][day] for code, count in shares.items() if count)
            total = money(value + cash)
            if previous is not None and not opening:
                daily = money(D(total) - previous)
        points.append(dict(day=day, total=total, daily=daily, missing=missing))
        previous = D(total) if total is not None else None
    return points


def refresh(engine):
    days = market.sessions(datetime.now(BEIJING))
    if not days:
        return
    with engine.connect() as conn:
        held = set(conn.scalars(sa.select(position_lots.c.code).distinct()))
        closed = {}
        # A fully sold position can still need historical prices.
        for code, payload in conn.execute(sa.select(position_events.c.code, position_events.c.payload)
                                          .where(position_events.c.code.not_in(held))):
            if payload["status"] == "done" and payload["action"] == "sell":
                day = payload["confirmed"] or payload["day"]
                if day >= days[0]:
                    closed[code] = max(day, closed.get(code, ""))
        items = conn.execute(sa.select(directory.c.code, directory.c.market)
                             .where(directory.c.code.in_(held.union(closed)))).all()
    for code, kind in items:
        try:
            if code in closed:
                with engine.connect() as conn:
                    if prices(conn, code, kind == "场内 ETF", closed[code]):
                        continue
            if kind == "场内 ETF":
                if not code.startswith(("5", "1")):
                    continue
                symbol = ("1." if code.startswith("5") else "0.") + code
                with httpx.Client(timeout=3, headers=funds.HEADERS) as client:
                    market.quotes(engine, client, symbol, True, days[-1], [])
            else:
                funds.sync(engine, code)
        except Exception:
            logger.exception("持仓行情更新失败 %s", code)
        time.sleep(1)


async def refresh_loop(engine):
    while True:
        try:
            await asyncio.to_thread(refresh, engine)
        except Exception:
            logger.exception("持仓行情检查失败")
        await asyncio.sleep(300)
