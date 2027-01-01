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


def history(conn, rows, events, days, qdii_results=None):
    entries = timeline(rows, events)
    if not entries or not days:
        return []
    markets = {e["code"]: e["channel"] == "broker" for e in entries}
    ledger_only = {lot["code"] for lot in rows
                   if lot.get("market") == "仅记账" and not funds.src.nav_only(lot)}
    for item in conn.execute(sa.select(directory).where(
            directory.c.code.in_(markets), directory.c.market == "")).mappings():
        if not funds.src.nav_only(item):
            ledger_only.add(item["code"])
    quotes = {code: {} if code in ledger_only else prices(conn, code, etf, days[0])
              for code, etf in markets.items()}
    if qdii_results is not None:
        for code in {lot["code"] for lot in rows if funds.src.qdii(lot["name"], lot["kind"])}:
            # Overseas funds may publish later or skip a domestic session. Replay on
            # actual NAV dates, without carrying the last price into the portfolio.
            nav_days = sorted(day for day in quotes[code] if day <= days[-1])
            trades = [entry for entry in entries if entry["code"] == code]
            series = replay(trades, quotes, nav_days, single_code=code)
            if not series:
                continue
            last = series[-1]
            day = last["day"]
            snapshot = dict(day=day, price=str(quotes[code][day]), total=last["total"], value=last["value"])
            if len(series) > 1 and last["daily"] is not None:
                start = series[-2]["day"]
                snapshot["from_day"] = start
                key = "interval" if any(start < d < day for d in days) else "daily"
                snapshot[key] = last["daily"]
            qdii_results[code] = snapshot
    return replay(entries, quotes, days)


def replay(entries, quotes, days, *, single_code=None):
    names = {item["code"]: item["name"] for item in entries if item.get("name")}
    shares = defaultdict(D)
    cash = defaultdict(D)
    previous = {}
    points = []
    index = 0
    for day in days:
        excluded = set()
        changed = set()
        while index < len(entries):
            item = entries[index]
            effective = item["confirmed"] or item["day"]
            if effective > day:
                break
            index += 1
            code = item["code"]
            changed.add(code)
            action = item["action"]
            quantity = D(item["shares"])
            if action == "split":
                quantity -= sum(D(lot["shares"]) for lot in item["before"].values())
            shares[code] += -quantity if action == "sell" else quantity
            if action in ("opening", "buy"):
                cash[code] -= D(item["amount"])
                if action == "opening":
                    cash[code] += D(item.get("prior_realized", 0))
            elif action in ("sell", "dividend"):
                cash[code] += D(item["amount"])  # Net sale proceeds already exclude fees.
            if effective < days[0] or action == "opening":
                excluded.add(code)
        if not index:
            continue
        current = {}
        missing = []
        for code, count in shares.items():
            if count and day not in quotes[code]:
                missing.append(code)
                excluded.add(code)
                current[code] = None
                continue
            current[code] = cash[code] + (count * quotes[code][day] if count else 0)
            if code in previous and previous[code] is None:
                excluded.add(code)
        # Compare identical sets of funds on both dates, including sales on this date.
        comparable = current.keys() - excluded
        total = [v for v in current.values() if v is not None]
        daily = None
        if comparable and (not excluded or any(shares[c] or c in changed for c in comparable)):
            # Round the change once, just like each fund's daily detail.
            daily = money(sum(current[c] - previous.get(c, D(0)) for c in comparable))
        point = dict(day=day, total=None, daily=None, missing=sorted(missing), daily_missing=sorted(excluded))
        if single_code:
            point["value"] = money(shares[single_code] * quotes[single_code][day])
        else:
            # Keep a closed position on its sale date, but not on later dates.
            point["funds"] = [
                dict(code=code, name=names.get(code, code),
                     daily=None if code in excluded else money(current[code] - previous.get(code, D(0))))
                for code in current if shares[code] or code in changed
            ]
        if total:
            point["partial_total" if missing else "total"] = money(sum(total))
        if daily is not None:
            point["partial_daily" if excluded else "daily"] = daily
        points.append(point)
        previous = current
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
        items = conn.execute(sa.select(directory).where(
            directory.c.code.in_(held.union(closed)))).mappings().all()
    for item in items:
        code, kind = item["code"], item["market"]
        if not kind and not funds.src.nav_only(item):
            continue  # Bookkeeping-only categories have no validated price pipeline.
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
