"""Read-only historical analysis. No trading signals or orders."""
import math
import statistics
import threading
import time
from datetime import date, datetime, timedelta
from decimal import Decimal

import httpx
import sqlalchemy as sa
from fastapi import HTTPException

from . import funds, market_source as src, trade
from .database import fund_series, insert_once, source_state
from .sources import BEIJING, cooldown

WINDOWS = (20, 60, 120, 240)
SOURCES = {"daily_bars": "东方财富 · 日线", "tencent_bars": "腾讯 · 日线",
           "fund_actions": "天天基金 · 分红拆分",
           "fund_portfolio": "天天基金 · 持仓与变动"}
LOCKS = {name: threading.Lock() for name in SOURCES}
INDICES = {"沪深300指数": "1.000300", "上证50指数": "1.000016", "中证500指数": "1.000905",
           "创业板指数": "0.399006", "中证1000指数": "1.000852", "深证成份指数": "0.399001"}
# Historical sessions for the trailing window only. Do not extend the order calendar.
CLOSED_2025 = {(1, 1), (4, 4), (6, 2)}
CLOSED_2025.update((1, d) for d in range(28, 32))
CLOSED_2025.update((2, d) for d in range(1, 5))
CLOSED_2025.update((5, d) for d in range(1, 6))
CLOSED_2025.update((10, d) for d in range(1, 9))


def sessions(now):
    current = now.date()
    if current.year != 2025 and current.year not in trade.HOLIDAYS:
        return []
    if (now.hour, now.minute) < (15, 10):
        current -= timedelta(days=1)
    days = []
    while len(days) <= max(WINDOWS) and current.year >= 2025:
        opened = (current.weekday() < 5 and (current.month, current.day) not in CLOSED_2025
                  if current.year == 2025 else trade.trading_day(current))
        if opened:
            days.append(current.isoformat())
        current -= timedelta(days=1)
    return days[::-1]


def snapshot(engine, source, resource, ttl, fetch, warnings, label):
    """Keep revisions, including adjustments to past prices. Never merge different bases."""
    with LOCKS[source]:
        now = int(time.time())
        with engine.connect() as conn:
            old = conn.execute(sa.select(fund_series).where(fund_series.c.resource == resource)
                               .order_by(fund_series.c.fetched.desc()).limit(1)).mappings().first()
            state = conn.execute(sa.select(source_state).where(
                source_state.c.source == source)).mappings().first()
        if old and now - old["checked"] < ttl:
            return old["payload"], old["checked"]
        if state and state["next_try"] > now:
            warnings.append(label + "来源退避中")
            return (old["payload"], old["checked"]) if old else (None, 0)
        try:
            payload = fetch()
            if old:
                previous = old["payload"]
                if source in ("daily_bars", "tencent_bars") and (max(payload) < max(previous) or any(
                        d >= min(payload) and d not in payload for d in previous)):
                    raise ValueError("行情缺失")
                if resource.startswith("holdings:") and payload["period"] < previous["period"]:
                    raise ValueError("报告期回退")
                if source == "fund_actions" and not previous.keys() <= payload.keys():
                    raise ValueError("历史权益事件缺失")
        except funds.ERRORS + (ArithmeticError,) as exc:
            failures = (state["failures"] if state else 0) + 1
            delay, msg = cooldown(exc, failures, now)
            transport = isinstance(exc, httpx.HTTPError) and (
                not isinstance(exc, httpx.HTTPStatusError) or exc.response.status_code >= 500)
            paused = funds.limited([exc]) or (failures >= 3 and transport)
            with engine.begin() as conn:
                insert_once(conn, source_state, dict(source=source))
                conn.execute(source_state.update().where(source_state.c.source == source).values(
                    message=msg, failures=failures if transport or paused else 0,
                    next_try=now + delay if paused else 0))
            warnings.append(label + ("更新失败，使用历史快照" if old else "暂不可用"))
            return (old["payload"], old["checked"]) if old else (None, 0)
        changed = not old or payload != old["payload"]
        with engine.begin() as conn:
            if changed:
                conn.execute(fund_series.insert().values(
                    resource=resource, fetched=now, checked=now, payload=payload))
            else:
                conn.execute(fund_series.update().where(fund_series.c.resource == resource,
                             fund_series.c.fetched == old["fetched"]).values(checked=now))
            insert_once(conn, source_state, dict(source=source))
            conn.execute(source_state.update().where(source_state.c.source == source).values(
                failures=0, next_try=0, last_ok=now, message="", received=len(payload), inserted=int(changed)))
        return payload, now


def quotes(engine, client, symbol, etf, expected, warnings):
    key = ("etf:" if etf else "index:") + symbol
    label = "ETF 日线" if etf else "对照指数"
    problems = []
    primary, checked = snapshot(engine, "daily_bars", key, 900,
        lambda: src.daily(client, symbol, etf), problems, "东方财富" + label)
    if primary and expected in primary:
        warnings.extend(problems)
        return primary, checked, "东方财富"
    backup, backup_at = snapshot(engine, "tencent_bars", "tx:" + key, 900,
        lambda: src.tencent(client, symbol, etf), problems, "腾讯" + label)
    if backup and (not primary or expected in backup or max(backup) > max(primary)):
        warnings.extend(p for p in problems if p.startswith("腾讯"))
        warnings.append(label + "主源缺失，改用腾讯" + ("（无成交额）" if etf else ""))
        return backup, backup_at, "腾讯"
    warnings.extend(problems)
    return primary or {}, checked, "东方财富"


def reference(profile):
    for field, label in (("benchmark", "业绩基准"), ("target", "跟踪标的")):
        name = profile.get(field, "").removesuffix("(价格)").removesuffix("收益率")
        if name in INDICES:
            return INDICES[name], name + " · " + label
    return INDICES["沪深300指数"], "沪深300指数 · 市场参照，非合同基准"


def nav_factor(prev, row, event):
    unit = Decimal(row["unit"])
    factor = (unit * Decimal(event.get("ratio", "1")) + Decimal(event.get("cash", "0"))) / Decimal(prev["unit"])
    if row["change"] is not None and abs((factor - 1) * 100 - Decimal(row["change"])) > Decimal("0.06"):
        raise ValueError("净值与分红拆分或日涨幅不符")
    return float(factor)


def metrics(values):
    changes = [b / a - 1 for a, b in zip(values, values[1:])]
    peak = values[0]
    drawdown = 0
    for value in values:
        peak = max(peak, value)
        drawdown = min(drawdown, value / peak - 1)
    return dict(gain=(values[-1] / values[0] - 1) * 100, drawdown=drawdown * 100,
                volatility=statistics.stdev(changes) * math.sqrt(252) * 100)


def calculate(days, navs, actions, bars, index, warnings):
    etf = bars is not None
    data = bars if etf else navs
    points = []
    # Build the contiguous suffix backwards so a gap outside 20 days cannot invalidate a 20-day window.
    for stamp in reversed(days):
        if stamp not in data or (etf and (not data[stamp]["lots"] or data[stamp]["amount"] == 0)):
            warnings.append(f"{stamp} 缺少有效" + ("行情" if etf else "净值") + "，跨缺口区间停算")
            break
        if etf:
            value = bars[stamp]["adjusted"]
        elif actions is None:
            warnings.append("无法核对分红拆分，净值收益停算")
            break
        elif not points:
            value = float(navs[stamp]["unit"])
        else:
            later = points[-1]["day"]
            if any(stamp < d < later for d in actions):
                warnings.append(f"{stamp} 至 {later} 存在未对齐的权益事件，跨该日区间停算")
                break
            try:
                value = points[-1]["value"] / nav_factor(navs[stamp], navs[later], actions.get(later, {}))
            except ValueError as exc:
                warnings.append(f"{later} {exc}，跨该日区间停算")
                break
        points.append(dict(day=stamp, value=value, reference=index.get(stamp)))
    points.reverse()
    periods = []
    for n in WINDOWS:
        if len(points) <= n:
            continue
        window = points[-n-1:]
        stats = metrics([p["value"] for p in window])
        if all(p["reference"] for p in window):
            relative = (window[-1]["reference"] / window[0]["reference"] - 1) * 100
            stats.update(reference=relative, excess=stats["gain"] - relative)
        elif "指数日期不全，部分区间无法对比" not in warnings:
            warnings.append("指数日期不全，部分区间无法对比")
        if etf:
            stats["avg_lots"] = statistics.mean(bars[p["day"]]["lots"] for p in window[1:])
            amounts = [bars[p["day"]]["amount"] for p in window[1:]]
            if None not in amounts:
                stats["avg_amount"] = statistics.mean(amounts)
        periods.append(dict(days=n, start=window[0]["day"], **stats))
    return dict(points=points, periods=periods, averages={str(n): statistics.mean(
        p["value"] for p in points[-n:]) for n in (20, 60) if len(points) >= n})


def load_series(engine, code, *, include_etf_actions=False):
    item = funds.lookup(engine, code)
    state = funds.sync(engine, code)
    etf = item["market"] == "场内 ETF"
    now = datetime.now(BEIJING)
    days = sessions(now)
    if not days:
        raise HTTPException(503, "交易日历尚未核实，暂不计算")
    with engine.connect() as conn:
        navs = {d: row for d, row in funds.latest(conn, code, (now.date() - timedelta(days=400)).isoformat()).items()
                if d <= days[-1]}
    warnings = []
    if state.get("message"):
        warnings.append(state["message"])
    symbol, label = reference(state["profile"])
    bars, actions = None, None
    provider = "天天基金"
    with httpx.Client(timeout=3, headers=funds.HEADERS) as client:
        if etf:
            if not code.startswith(("5", "1")):
                raise HTTPException(422, "场内证券市场待核实")
            security = ("1." if code.startswith("5") else "0.") + code
            bars, checked, provider = quotes(engine, client, security, True, days[-1], warnings)
            bars = {d: row for d, row in bars.items() if d <= days[-1]}
        if not etf or include_etf_actions:
            actions, action_at = snapshot(engine, "fund_actions", "actions:" + code, 3600,
                lambda: src.actions(code, client.get(f"{src.BASE}fhsp_{code}.html").raise_for_status().text),
                warnings, "分红拆分")
            if not etf:
                checked = action_at
            if now.timestamp() - action_at >= 3600:
                actions = None
        index, index_at, index_source = quotes(engine, client, symbol, False, days[-1], warnings)
    meta = dict(checked=checked, nav_checked=state["checked_at"], reference=label, index_checked=index_at,
                source=provider, index_source=index_source)
    return item, days, navs, bars, actions, index, meta, warnings


def analyze(engine, code):
    item, days, navs, bars, actions, index, meta, warnings = load_series(engine, code)
    etf = item["market"] == "场内 ETF"
    last = max(bars if etf else navs, default="")
    nav_day = max(navs, default="")
    if last != days[-1]:
        warnings.append("数据过期或缺失，本次不计算收益与风险")
        result = dict(points=[], periods=[], averages={})
    else:
        result = calculate(days, navs, actions, bars, index or {}, warnings)
    if etf:
        result["bars"] = [dict(day=d, **bars[d]) for d in sorted(bars)[-241:]]
        if last:
            result["close"] = bars[last]["close"]
        if nav_day:
            result["nav"] = float(navs[nav_day]["unit"])
        if last and nav_day:
            result["lag"] = (date.fromisoformat(last) - date.fromisoformat(nav_day)).days
        if last == nav_day == days[-1] and result["points"]:
            result["premium"] = (result["close"] / result["nav"] - 1) * 100
        else:
            warnings.append("缺少最新同日收盘价和净值，折溢价待核实")
    return dict(code=code, etf=etf, expected=days[-1], last=last, nav_day=nav_day, warnings=warnings,
                **meta, **result)


def portfolio(engine, code):
    if funds.lookup(engine, code)["market"] != "场外基金":
        raise HTTPException(422, "当前仅提供场外基金季报持仓")
    warnings = []
    result = dict(code=code, warnings=warnings)
    with httpx.Client(timeout=3, headers=funds.HEADERS) as client:
        def get(key, label, fetch, period=""):
            resource = f"{key}:{code}" + (f":{period}" if period else "")
            data, checked = snapshot(engine, "fund_portfolio", resource, 21600, fetch, warnings, label)
            result[key + "_checked"] = checked
            return data

        holdings = get("holdings", "持仓与季报披露日", lambda: src.disclosure(client, code))
        if holdings:
            result.update(holdings)
            period = holdings["period"]
            result["sectors"] = get("sectors", "同期行业配置", lambda: src.sectors(
                code, period, client.get(src.F10 + "HYPZ/", params=dict(
                    fundCode=code, year=period[:4])).raise_for_status().json()), period)
            if (datetime.now(BEIJING).date() - date.fromisoformat(period)).days > 135:
                warnings.append("报告期已超过 135 天，请核对最新披露")
        for key, label, page in (("managers", "经理变更", "jjjl"), ("assets", "规模变动", "zcpz")):
            result[key] = get(key, label, lambda: src.changes(code, client.get(
                f"{src.BASE}{page}_{code}.html").raise_for_status().text, key == "managers"))
    return result
