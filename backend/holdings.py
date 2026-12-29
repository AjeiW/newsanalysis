"""Account holdings and valuation of remaining shares."""
from collections import defaultdict
from datetime import date, datetime
from decimal import Decimal as D, ROUND_HALF_UP

import sqlalchemy as sa
from fastapi import HTTPException
from pydantic import BaseModel, Field

from . import backtest, funds, market, trade
from .database import (position_events, fund_navs, fund_series, insert_once, position_lots as lots,
                       risk_plans as plans)
from .sources import BEIJING
from .ledger import guard_legacy, lock_owner


class Lot(BaseModel):
    code: str = Field(pattern=r"^[0-9]{6}$")
    version: int = Field(ge=0, le=2147483646)
    bought: date
    confirmed: date | None = None
    channel: trade.Channel
    shares: D = Field(gt=0, max_digits=15, decimal_places=4)
    cost: D = Field(gt=0, max_digits=16, decimal_places=2)


class Plan(BaseModel):
    version: int = Field(ge=0, le=2147483646)
    months: int = Field(ge=1, le=1200)
    cash: D = Field(ge=0, max_digits=16, decimal_places=2)
    need: D = Field(ge=0, max_digits=16, decimal_places=2)
    due: date | None = None
    max_loss: D = Field(gt=0, le=100, decimal_places=2)
    max_weight: D = Field(gt=0, le=100, decimal_places=2)


def save(engine, email, body, lot_id=None):
    today = datetime.now(BEIJING).date()
    data = body.model_dump(mode="json", exclude={"version"})
    if lot_id is None:
        if body.need and (not body.due or body.due < today):
            raise HTTPException(422, "请填写今天或以后的用款日期")
        if not body.need:
            data["due"] = None
        table, key = plans, dict(email=email)
    else:
        item = funds.lookup(engine, body.code)
        etf = item["market"] == "场内 ETF"
        if not date(1990, 1, 1) <= body.bought <= today:
            raise HTTPException(422, "请核对买入日期")
        if etf:
            if (body.channel != "broker" or body.shares != int(body.shares) or body.confirmed
                    or body.bought.weekday() >= 5 or trade.trading_day(body.bought) is False):
                raise HTTPException(422, "ETF 须填交易日、券商渠道及整数份额")
        elif body.channel == "broker" or not body.confirmed or not body.bought <= body.confirmed <= today:
            raise HTTPException(422, "场外须填写实际确认日，不能早于买入或晚于今天")
        data.update(name=item["name"], market=item["market"], kind=item["kind"])
        table, key = lots, dict(email=email, id=lot_id, code=body.code)
    with engine.begin() as conn:
        if lot_id is not None:
            lock_owner(conn, email)
            guard_legacy(conn, email, lot_id, body.code, body.channel)
        if not body.version:
            changed = insert_once(conn, table, dict(key, version=1, payload=data))
        else:
            changed = conn.execute(table.update().filter_by(**key, version=body.version)
                                   .values(version=body.version+1, payload=data)).rowcount
        if not changed:
            raise HTTPException(409, "记录已变更，请刷新后重试")
    return {"ok": True}


def remove(engine, email, lot_id, version):
    with engine.begin() as conn:
        lock_owner(conn, email)
        guard_legacy(conn, email, lot_id)
        if not conn.execute(lots.delete().where(lots.c.email == email, lots.c.id == lot_id,
                                               lots.c.version == version)).rowcount:
            raise HTTPException(409, "记录已变更，请刷新后重试")
    return {"ok": True}


def records(conn, email):
    plan = conn.execute(sa.select(plans).where(plans.c.email == email)).mappings().first()
    rows = conn.execute(sa.select(lots).where(lots.c.email == email)
                        .order_by(lots.c.code, lots.c.id)).mappings()
    return (dict(plan["payload"], version=plan["version"]) if plan else None,
            [dict(r["payload"], id=r["id"], version=r["version"]) for r in rows])


def money(value):
    return format(value.quantize(D(".01"), rounding=ROUND_HALF_UP), "f")


def cached(conn, resource):
    return conn.execute(sa.select(fund_series).where(fund_series.c.resource == resource)
                        .order_by(fund_series.c.fetched.desc()).limit(1)).mappings().first()


def quote(conn, code, etf, expected):
    if not expected:
        return None
    if etf:
        resource = "etf:" + ("1." if code.startswith("5") else "0.") + code
        candidates = []
        for prefix, source in (("", "东方财富"), ("tx:", "腾讯")):
            snapshot = cached(conn, prefix + resource)
            if snapshot and expected in snapshot["payload"]:
                bar = snapshot["payload"][expected]
                if bar["lots"] and bar["amount"] != 0:
                    candidates.append(dict(price=str(bar["close"]), day=expected,
                                           source=source, checked=snapshot["checked"]))
        return max(candidates, key=lambda r: r["checked"], default=None)
    row = conn.execute(sa.select(fund_navs).where(fund_navs.c.code == code, fund_navs.c.day == expected)
                       .order_by(fund_navs.c.fetched.desc()).limit(1)).mappings().first()
    if row:
        return dict(price=row["unit"], day=expected, source="天天基金", checked=row["fetched"])


def redemption(lot, rules, now, gross):
    if not lot["confirmed"]:
        return dict(fee_note="期初持有时间未知，赎回费待核实")
    if lot["channel"] == "alipay":
        return dict(fee_note="支付宝赎回费率待核实")
    if lot["channel"] != "ttfund":
        return dict(fee_note="其他渠道费率待核实")
    if not backtest.supported(lot):
        return dict(fee_note="特殊持有期或开放日需核实")
    if not rules or not 0 <= now.timestamp() - rules["checked"] < 900:
        return dict(fee_note="渠道规则需刷新")
    terms = rules["terms"]
    if (terms["code"] != lot["code"] or terms["fields"].get("卖出确认日") != "T+1"
            or terms["fields"].get("赎回状态") != "开放赎回"):
        return dict(fee_note="赎回确认规则待核实")
    day = now.date()
    if trade.trading_day(day) is None:
        return dict(fee_note="交易日历待核实")
    same = trade.trading_day(day) and now.hour < 15
    trade_date = day if same else trade.advance(day, 1)
    confirmed = trade.advance(trade_date, 1) if trade_date else None
    if not confirmed:
        return dict(fee_note="确认日超出交易日历")
    days = (confirmed - date.fromisoformat(lot["confirmed"])).days
    rate = trade.tier(terms["sell"], days, "天")
    percent = trade.value(rate or "", "%")
    info = dict(held_days=days, redeem_day=str(confirmed), rules_at=rules["checked"])
    if percent is None or not 0 <= percent <= 100:
        return dict(info, fee_note="该持有期费率待核实")
    return dict(info, fee=money(gross * percent / 100), rate=rate,
                fee_note="按当前费率试算，顺延日需重查" if not same else "按该批全部赎回试算")


def overview(engine, email, *, include_earnings=False):
    now = datetime.now(BEIJING)
    days = market.sessions(now)
    expected = days[-1] if days else ""
    groups = defaultdict(list)
    positions = []
    with engine.connect() as conn:
        plan, rows = records(conn, email)
        events = [dict(payload, id=event_id) for event_id, payload in conn.execute(
            sa.select(position_events.c.id, position_events.c.payload)
            .where(position_events.c.email == email).order_by(position_events.c.seq))
            if payload["status"] == "done"]
        managed = {(event["code"], event["channel"]) for event in events}
        if include_earnings:
            from .earnings import history
            curve = history(conn, rows, events, days)
        for lot in rows:
            if (lot["code"], lot["channel"]) in managed:
                lot["managed"] = True
            groups[lot["code"]].append(lot)
        for code, batches in groups.items():
            first = batches[0]
            etf = first["market"] == "场内 ETF"
            q = quote(conn, code, etf, expected)
            rules = funds.latest_terms(conn, code) if not etf else None
            cost = sum(D(lot["cost"]) for lot in batches)
            total = sum(D(lot["shares"]) for lot in batches)
            pos = dict(code=code, name=first["name"], etf=etf, lots=batches, cost=money(cost),
                       shares=str(total), average=format(cost / total, ".6f"), quote=q)
            positions.append(pos)
            if not q or any((lot["confirmed"] or lot["bought"]) > expected for lot in batches):
                pos["warning"] = "缺少可覆盖所有批次的最新收盘价或净值，请更新数据"
                continue
            for lot in batches:
                gross = D(lot["shares"]) * D(q["price"])
                lot.update(value=money(gross), profit=money(gross - D(lot["cost"])))
                if not etf:
                    lot.update(redemption(lot, rules, now, gross))
            value = total * D(q["price"])
            pos.update(value=money(value), profit=money(value-cost), gain=money((value-cost)*100/cost) if cost else None)
            if all("fee" in lot for lot in batches):
                pos["fee"] = money(sum(D(lot["fee"]) for lot in batches))
    cost = sum((D(p["cost"]) for p in positions), D(0))
    result = dict(positions=positions, plan=plan, expected=expected, cost=money(cost),
                  complete=all("value" in p for p in positions), generated=int(now.timestamp()))
    if include_earnings:
        result["earnings"] = curve
    if plan:
        result["gap"] = money(max(D(0), D(plan["need"]) - D(plan["cash"])))
    if result["complete"]:
        value = sum((D(p["value"]) for p in positions), D(0))
        result.update(value=money(value), profit=money(value-cost))
        for p in positions:
            if value > 0:
                weight = D(p["value"]) * 100 / value
                p["weight"] = money(weight)
                if plan:
                    p["over"] = weight > D(plan["max_weight"])
    return result
