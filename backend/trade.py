"""Read-only checks for one ordinary fund order. No order or personal amount is stored."""
import operator
import re
from datetime import date, datetime, timedelta
from decimal import Decimal, ROUND_HALF_UP
from typing import Literal

import sqlalchemy as sa
from pydantic import BaseModel, Field

from . import fund_source, funds
from .database import fund_navs
from .sources import BEIJING

# SSE notice 2025-45 and SZSE 2025-12-22. Do not extrapolate across an unverified year.
CLOSED = {(1, 1), (1, 2), (4, 6), (5, 1), (5, 4), (5, 5), (6, 19), (9, 25)}
CLOSED.update((2, d) for d in range(15, 24))
CLOSED.update((10, d) for d in range(1, 8))
# SSE 2026-4229 and SZSE 2026-492. Weekends are handled separately.
CLOSED_2027 = {(1, 1), (4, 5), (5, 3), (5, 4), (5, 5), (6, 9), (9, 15)}
CLOSED_2027.update((2, d) for d in range(5, 14))
CLOSED_2027.update((10, d) for d in range(1, 8))
HOLIDAYS = {2026: CLOSED, 2027: CLOSED_2027}
UNKNOWN = "待核实"
CENT = Decimal("0.01")


Channel = Literal["ttfund", "alipay", "tengan", "broker", "other"]


class TradeInput(BaseModel):
    channel: Channel
    side: Literal["buy", "sell"]
    amount: Decimal | None = Field(None, gt=0, max_digits=15, decimal_places=2)
    additional: bool = False
    used: Decimal | None = Field(None, ge=0, max_digits=15, decimal_places=2)
    shares: Decimal | None = Field(None, gt=0, max_digits=16, decimal_places=4)
    available: Decimal | None = Field(None, ge=0, max_digits=16, decimal_places=4)
    days: int | None = Field(None, ge=0, le=100000)
    price: Decimal | None = Field(None, gt=0, max_digits=10, decimal_places=3)
    commission: Decimal | None = Field(None, ge=0, le=100, decimal_places=5)
    minimum: Decimal | None = Field(None, ge=0, max_digits=10, decimal_places=2)


def trading_day(day):
    if day.year not in HOLIDAYS:
        return None
    return day.weekday() < 5 and (day.month, day.day) not in HOLIDAYS[day.year]


def advance(day, count):
    while day and count:
        day += timedelta(days=1)
        opened = trading_day(day)
        if opened is None:
            return None
        if opened:
            count -= 1
    return day


def value(text, unit):
    match = re.fullmatch(r"([0-9]+(?:\.[0-9]+)?)(万|亿)?" + unit, text.replace(",", "").strip())
    if match:
        return Decimal(match[1]) * {None: 1, "万": 10000, "亿": 100000000}[match[2]]


def tier(table, quantity, unit):
    """Only match an unambiguous band. Never assume the length of a contract year."""
    comparisons = {"小于": operator.lt, "大于": operator.gt, "小于等于": operator.le, "大于等于": operator.ge}
    hits = []
    for label, fee in table:
        for part in label.replace(" ", "").split("，"):
            condition = re.fullmatch(r"(小于等于|大于等于|小于|大于)(.+)", part)
            if not condition:
                return None
            limit = value(condition[2], unit)
            if limit is None:
                return None
            if not comparisons[condition[1]](quantity, limit):
                break
        else:
            hits.append(fee)
    return hits[0] if len(hits) == 1 else None


def cash(amount):
    return f"{amount.quantize(CENT, rounding=ROUND_HALF_UP):f} 元"


def purchase_fee(band, amount):
    if not band:
        return None
    if band.startswith("每笔"):
        fixed = value(band[2:], "元")
        return cash(fixed) if fixed is not None and fixed <= amount else None
    costs = []
    for rate in band.split("|"):
        percent = value(rate, "%")
        if percent is None or percent > 100:
            return None
        costs.append(cash(amount - amount / (1 + percent / 100)))
    if len(costs) == 1:
        return costs[0]
    if len(costs) == 2:
        return f"原费 {costs[0]} · 渠道优惠 {costs[1]}"


def otc(item, order, now, terms, nav, facts, blocked, unknown):
    buy = order.side == "buy"
    field = terms["fields"]
    state = field.get("申购状态" if buy else "赎回状态", "")
    facts["渠道状态"] = state or UNKNOWN
    if state.startswith(("暂停", "封闭", "不开放")):
        blocked.append("渠道显示" + state)
    elif state not in (("开放申购", "限大额") if buy else ("开放赎回",)):
        unknown.append("渠道开放状态不明确")
    special = fund_source.special_calendar(item)
    if special:
        unknown.append("特殊开放日或锁定期须按合同和批次核实")
    today = now.date()
    opened = trading_day(today)
    if opened is None:
        unknown.append("该年度交易日历未核实")
    elif not special:
        same = opened and now.hour < 15
        effective = today if same else advance(today, 1)
        facts["当日有效"] = "预计是" if same else "否，按下一开放日预估"
        facts["一般截止"] = "北京时间 15:00 前提交并受理"
        if not effective:
            unknown.append("下个交易日超出已核实日历")
        elif not same:
            unknown.append("顺延日的开放状态与渠道受理须重新核对")
        if effective and not blocked:
            facts["若受理 · T 日"] = str(effective)
            confirm = field.get("买入确认日" if buy else "卖出确认日", "")
            lag = re.fullmatch(r"T\+([0-9]{1,2})", confirm)
            day = advance(effective, int(lag[1])) if lag else None
            facts["预计确认"] = f"{day}（{confirm}）" if day else UNKNOWN
    if not buy:
        facts["到账时间"] = "待核实，确认日与到账日不同"

    if buy:
        key = "追加购买" if order.additional else "首次购买"
        floor = field.get(key, field.get("申购起点", ""))
        cap = field.get("日累计申购限额", "")
        facts[key + "起点"] = floor or UNKNOWN
        facts["日累计上限"] = cap or UNKNOWN
        amount = order.amount
        if amount is None:
            unknown.append("请填写拟申购金额")
            return
        threshold = value(floor, "元")
        if threshold is None:
            unknown.append("申购起点未核实")
        elif amount < threshold:
            blocked.append("未达到" + key + "起点")
        if cap != "无限额" or state == "限大额":
            limit = value(cap, "元")
            if limit is None:
                unknown.append("日累计额度未核实")
            elif amount + (order.used or 0) > limit:
                blocked.append("超过该申请日累计申购限额")
            elif order.used is None:
                unknown.append("请填写同一申请日已申购金额，无则填 0")
        if field.get("持仓上限") != "无限额":
            unknown.append("持仓上限及剩余额度待核实")
        band = tier(terms["buy"], amount, "元")
        facts["申购费率"] = band or UNKNOWN
        facts["申购费试算"] = purchase_fee(band, amount) or UNKNOWN
    else:
        floor = field.get("最小赎回份额", "")
        remain = field.get("部分赎回最低保留份额", "")
        facts["最低赎回"] = floor or UNKNOWN
        facts["最低保留"] = remain or UNKNOWN
        shares = order.shares
        if shares is None:
            unknown.append("请填写拟赎回份额")
            return
        low = value(floor, "份")
        if low is None:
            unknown.append("最低赎回份额未知")
        elif shares < low:
            if shares == order.available:
                unknown.append("低于最低份额的全部赎回须确认渠道规则")
            else:
                blocked.append("低于最小赎回份额")
        if order.available is not None and shares < order.available:
            minimum = value(remain, "份")
            if minimum is None:
                unknown.append("部分赎回最低保留份额未披露")
            elif order.available - shares < minimum:
                blocked.append("部分赎回后剩余份额不足")
        band = tier(terms["sell"], order.days, "天") if order.days is not None else None
        facts["赎回费率"] = band or UNKNOWN
        if order.days is None:
            unknown.append("需核对该批次的实际持有天数")
        percent = value(band or "", "%")
        facts["赎回费试算"] = UNKNOWN
        if nav and 0 <= (today - date.fromisoformat(nav["day"])).days <= 7 and percent is not None and percent <= 100:
            gross = shares * Decimal(nav["unit"])
            facts["参考净值"] = f'{nav["unit"]}（{nav["day"]}，非成交净值）'
            facts["赎回费试算"] = cash(gross * percent / 100)


def etf(item, order, now, facts, blocked, unknown):
    code = item["code"]
    exchange = "上交所" if code.startswith("5") else "深交所" if code.startswith("15") else ""
    facts["交易渠道"] = (exchange or UNKNOWN) + " · 券商普通竞价"
    if not exchange or item["kind"] != "指数型-股票":
        unknown.append("产品市场或类别待核实")
        return
    opened = trading_day(now.date())
    clock = now.strftime("%H:%M")
    if opened is None or now.date() < date(2026, 7, 6):
        unknown.append("当前规则或交易日历未覆盖该日期")
    elif not opened:
        blocked.append("交易所休市")
    elif "09:15" <= clock < "09:25":
        facts["竞价阶段"] = "开盘集合竞价"
    elif "09:30" <= clock < "11:30" or "13:00" <= clock < "14:57":
        facts["竞价阶段"] = "连续竞价"
    elif "14:57" <= clock < "15:00":
        facts["竞价阶段"] = "收盘集合竞价"
    else:
        blocked.append("不在普通竞价申报时段")
        if "15:05" <= clock < "15:30":
            facts["盘后固定价格"] = "另行委托，须核实券商支持及停牌状态"
    facts["竞价时段"] = "09:15–09:25、09:30–11:30、13:00–15:00"
    facts["回转限制"] = "普通境内股票 ETF 当日买入不可当日卖出"
    unknown.append("实时停牌、涨跌幅、账户权限和券商受理未接入")
    shares = order.shares
    if shares is None:
        unknown.append("请填写委托份额")
        return
    if shares % 1 or (order.side == "buy" and shares % 100):
        blocked.append("份额须为整数，买入须为 100 份的整数倍")
    elif order.side == "sell" and order.available is not None and shares % 100 not in (0, order.available % 100):
        blocked.append("不足 100 份的零头应一次性卖出")
    if order.price is None:
        unknown.append("请填写委托价，不能用基金净值代替")
        return
    gross = order.price * shares
    facts["委托金额"] = cash(gross)
    facts["券商佣金试算"] = UNKNOWN
    if order.commission is not None and order.minimum is not None:
        facts["券商佣金试算"] = cash(max(gross * order.commission / 10000, order.minimum))


def evaluate(item, order, now, snapshot=None, nav=None):
    now = now.astimezone(BEIJING)
    listed = item["market"] == "场内 ETF"
    blocked, unknown = [], []
    facts = {"核对时间": now.strftime("%Y-%m-%d %H:%M:%S 北京时间")}
    supported = order.channel == ("broker" if listed else "ttfund")
    if supported and order.side == "sell":
        if order.available is None:
            unknown.append("请提供实际可用份额，扣除冻结及不可卖出部分")
        elif order.shares is not None and order.shares > order.available:
            blocked.append("超过当前可用份额")
    if order.channel == "alipay" and not listed:
        facts["交易渠道"] = "支付宝 · 场外基金"
        unknown.append("支付宝的开放状态、限额、费率和确认时间待核实，请以支付宝交易页面为准。")
    elif not supported:
        unknown.append("所选渠道没有适用规则，不能套用其他渠道条件")
    elif listed:
        etf(item, order, now, facts, blocked, unknown)
    else:
        facts["交易渠道"] = "天天基金 · 场外普通申赎"
        if snapshot:
            checked = datetime.fromtimestamp(snapshot["checked"], BEIJING)
            facts["规则核对"] = checked.strftime("%Y-%m-%d %H:%M")
        if not snapshot or snapshot["terms"]["code"] != item["code"] or not 0 <= now.timestamp() - snapshot["checked"] < 900:
            unknown.append("渠道规则缺失或过期，暂不试算")
        else:
            otc(item, order, now, snapshot["terms"], nav, facts, blocked, unknown)
    if blocked:
        for label in ("预计确认", "若受理 · T 日", "当日有效"):
            facts.pop(label, None)
    # Never let a pre-cutoff check remain on screen during the next session.
    expires = now + timedelta(minutes=15)
    boundaries = ((9, 15), (9, 25), (9, 30), (11, 30), (13, 0), (14, 57),
                  (15, 0), (15, 5), (15, 30)) if listed else ((15, 0),)
    for hour, minute in (*boundaries, (0, 0)):
        edge = now.replace(hour=hour, minute=minute, second=0, microsecond=0)
        if hour == 0:
            edge += timedelta(days=1)
        if now < edge < expires:
            expires = edge
    if snapshot and 0 <= now.timestamp() - snapshot["checked"] < 900:
        expires = min(expires, datetime.fromtimestamp(snapshot["checked"] + 900, BEIJING))
    return dict(code=item["code"], side=order.side, channel=order.channel, expires=int(expires.timestamp()),
                status="blocked" if blocked else "unknown" if unknown else "conditional",
                facts=facts, reasons=blocked + unknown)


def check(engine, code, order):
    item = funds.lookup(engine, code)
    snapshot = nav = None
    if item["market"] == "场外基金" and order.channel == "ttfund":
        snapshot = funds.trade_snapshot(engine, code)
        with engine.connect() as conn:
            nav = conn.execute(sa.select(fund_navs).where(fund_navs.c.code == code)
                               .order_by(fund_navs.c.day.desc(), fund_navs.c.fetched.desc())
                               .limit(1)).mappings().first()
    return evaluate(item, order, datetime.now(BEIJING), snapshot, nav)
