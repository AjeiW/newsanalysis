"""Confirmed trades update lots atomically. Only the latest change per channel can be undone."""
from datetime import date, datetime
from decimal import Decimal as D, ROUND_HALF_UP
from typing import Literal

import sqlalchemy as sa
from fastapi import HTTPException
from pydantic import BaseModel, Field

from . import funds, trade
from .database import position_events as events, position_lots as lots, users
from .sources import BEIJING


class Entry(BaseModel):
    code: str = Field(pattern=r"^[0-9]{6}$")
    channel: trade.Channel
    action: Literal["buy", "sell", "opening", "dividend", "reinvest", "split"]
    status: Literal["done", "cancelled", "failed"] = "done"
    day: date
    confirmed: date | None = None
    shares: D = Field(default=D(0), ge=0, max_digits=15, decimal_places=4)
    amount: D = Field(default=D(0), ge=0, max_digits=16, decimal_places=2)
    fee: D = Field(default=D(0), ge=0, max_digits=16, decimal_places=2)
    order: Literal["oldest", "newest", ""] = ""


def lock_owner(conn, email):
    # PostgreSQL row lock and SQLite write lock before reading remaining balances.
    conn.execute(users.update().where(users.c.email == email).values(enabled=users.c.enabled))


def scope(table, email, code, channel):
    return (table.c.email == email) & (table.c.code == code) & (table.c.channel == channel)


def latest(conn, email, code, channel):
    query = sa.select(events).where(scope(events, email, code, channel)).order_by(events.c.seq.desc())
    return next((r for r in conn.execute(query).mappings() if r.payload["status"] == "done"), None)


def guard_legacy(conn, email, lot_id, code=None, channel=None):
    old = conn.scalar(sa.select(lots.c.payload).where(lots.c.email == email, lots.c.id == lot_id))
    if (old and latest(conn, email, old["code"], old["channel"])) or (
            code and latest(conn, email, code, channel)):
        raise HTTPException(409, "该渠道已启用交易记录，请从交易记录更正")


def history(engine, email):
    seen = set()
    items = []
    with engine.connect() as conn:
        query = sa.select(events).where(events.c.email == email).order_by(events.c.seq.desc())
        for row in conn.execute(query).mappings():
            item = dict(row.payload, id=row.id)
            item.pop("before", None)
            key = (row.code, row.channel)
            if item["status"] == "done":
                item["undoable"] = key not in seen
                seen.add(key)
            items.append(item)
    return dict(items=items)


def check(condition, message):
    if not condition:
        raise HTTPException(422, message)


def cents(value):
    return value.quantize(D(".01"), rounding=ROUND_HALF_UP)


def record(engine, email, event_id, body):
    fund = funds.lookup(engine, body.code, allow_ledger=True)
    etf = fund["market"] == "场内 ETF"
    check(etf == (body.channel == "broker"), "请核对交易渠道")
    today = datetime.now(BEIJING).date()
    day = body.confirmed or body.day
    check(date(1990, 1, 1) <= body.day <= day <= today, "请核对申请和确认日期")
    data = body.model_dump(mode="json")
    data["name"] = fund["name"]
    with engine.begin() as conn:
        lock_owner(conn, email)
        old = conn.scalar(sa.select(events.c.payload).where(events.c.email == email, events.c.id == event_id))
        if old:
            if all(old[k] == v for k, v in data.items()):
                return {"ok": True}
            raise HTTPException(409, "记录已变更，请刷新")
        if body.status == "done":
            prev = latest(conn, email, body.code, body.channel)
            if prev:
                check(str(day) >= (prev.payload["confirmed"] or prev.payload["day"]),
                      "请按确认日期从早到晚录入，同日按实际顺序")
            rows = conn.execute(sa.select(lots).where(
                lots.c.email == email, lots.c.code == body.code).order_by(lots.c.id)).mappings()
            current = {r.id: r.payload for r in rows if r.payload["channel"] == body.channel}
            check(all((p["confirmed"] or p["bought"]) <= str(day) for p in current.values()),
                  "已有较晚的持仓，请核对是否重复补录")
            data["before"] = {}
            apply_entry(conn, email, event_id, body, data, current, fund, etf)
        conn.execute(events.insert().values(email=email, id=event_id, code=body.code,
                                            channel=body.channel, payload=data))
    return {"ok": True}


def apply_entry(conn, email, event_id, b, data, current, fund, etf):
    action = b.action
    if action in ("buy", "sell"):
        if etf:
            check(not b.confirmed and b.day.weekday() < 5 and trade.trading_day(b.day) is not False,
                  "ETF 请填实际成交交易日")
        else:
            check(b.confirmed, "请填写实际确认日期")
    else:
        check(not b.confirmed, "请直接填写生效日期")
    check(action == "sell" or not (b.fee or b.order), "仅卖出需要填写费用和扣减顺序")
    if action != "dividend":
        check(b.shares > 0 and (not etf or b.shares == int(b.shares)), "份额须为正，ETF 须为整数")
    if action in ("opening", "buy", "reinvest"):
        if action == "opening":
            check(not current, "该渠道已有持仓，请勿重复录入期初余额")
        if action == "reinvest":
            check(current and not b.amount, "红利再投需要已有持仓，新增投入为零")
        else:
            check(b.amount > 0, "请输入含费总成本")
        payload = dict(code=b.code, name=fund["name"], kind=fund["kind"], market=fund["market"],
                       channel=b.channel, bought=str(b.day), confirmed=data["confirmed"],
                       shares=str(b.shares), cost=str(cents(b.amount)), origin=action)
        if action == "reinvest" and not etf:
            payload["confirmed"] = str(b.day)
        check(not conn.scalar(sa.select(lots.c.id).where(lots.c.email == email, lots.c.id == event_id)),
              "批次编号重复")
        conn.execute(lots.insert().values(email=email, id=event_id, code=b.code, version=1, payload=payload))
        return
    check(current, "该渠道暂无持仓，请先记买入或录入现有持仓")
    if action == "dividend":
        check(b.amount > 0 and not b.shares, "请填写实际到账分红")
        return
    total = sum(D(p["shares"]) for p in current.values())
    if action == "sell":
        check(b.shares <= total, "卖出份额超过该渠道持仓")
        check(len(current) == 1 or b.shares == total or b.order, "多批部分卖出，请先核对渠道扣减顺序")
    else:
        check(not b.amount, "折算只需填写折算后总份额")
    # Same-day trades follow entry order, not random UUID order.
    sequence = dict(conn.execute(sa.select(events.c.id, events.c.seq).where(
        scope(events, email, b.code, b.channel))).all())
    ids = sorted(current, key=lambda i: (current[i]["confirmed"] or current[i]["bought"],
                                         current[i]["bought"], sequence.get(i, 0)), reverse=b.order == "newest")
    remaining = b.shares
    removed = D(0)
    for i in ids:
        p = current[i]
        shares, cost = D(p["shares"]), D(p["cost"])
        if action == "sell":
            if not remaining:
                break
            taken = min(remaining, shares)
            remaining -= taken
            new = shares - taken
            debit = cents(cost * taken / shares)
            removed += debit
            cost -= debit
        else:
            new = remaining if i == ids[-1] else (shares * b.shares / total).quantize(
                D(1) if etf else D(".0001"), rounding=ROUND_HALF_UP)
            check(new > 0, "折算精度不足，请核对批次")
            remaining -= new
        data["before"][i] = p
        match = (lots.c.email == email) & (lots.c.id == i)
        if new:
            conn.execute(lots.update().where(match).values(
                version=lots.c.version + 1, payload=dict(p, shares=str(new), cost=str(cost), managed=True)))
        else:
            conn.execute(lots.delete().where(match))
    if action == "sell":
        data.update(removed=str(removed), realized=str(cents(b.amount - removed)))


def undo(engine, email, event_id):
    with engine.begin() as conn:
        lock_owner(conn, email)
        match = (events.c.email == email) & (events.c.id == event_id)
        row = conn.execute(sa.select(events).where(match)).mappings().first()
        if not row:
            raise HTTPException(404, "未找到交易")
        last = latest(conn, email, row.code, row.channel)
        if not last or last.id != event_id:
            raise HTTPException(409, "只能撤回该基金该渠道最后一笔有效记录")
        data = row.payload
        if data["action"] in ("buy", "opening", "reinvest"):
            conn.execute(lots.delete().where(lots.c.email == email, lots.c.id == event_id))
        for i, p in data.pop("before").items():
            conn.execute(lots.delete().where(lots.c.email == email, lots.c.id == i))
            conn.execute(lots.insert().values(email=email, id=i, code=row.code, version=row.seq+1, payload=p))
        conn.execute(events.update().where(match).values(payload=dict(data, status="undone")))
    return {"ok": True}
