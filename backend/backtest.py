"""On-demand research reports and daily capture for watched funds."""
import asyncio
import logging
from datetime import datetime

import sqlalchemy as sa
from fastapi import HTTPException

from . import fund_source, funds, market, replay, simulation, trade
from .database import fund_observations, fund_watch, funds as directory
from .sources import BEIJING

logger = logging.getLogger("brief")


def supported(item):
    if item["market"] == "场内 ETF":
        return item["code"].startswith(("5", "15")) and item["kind"] == "指数型-股票"
    return item["market"] == "场外基金" and not fund_source.special_calendar(item)


def capture(engine, code):
    item, days, navs, bars, actions, index, meta, warnings = market.load_series(
        engine, code, include_etf_actions=True)
    if not supported(item):
        raise HTTPException(422, "暂不模拟特殊开放期、锁定期或市场未核实的基金")
    etf = item["market"] == "场内 ETF"
    prices = bars if etf else navs
    series = []
    if actions is None:
        warnings.append("分红拆分未核实，暂停测算")
    elif days[-1] not in prices:
        warnings.append("尚无最新完整交易日数据，暂停测算")
    else:
        series = replay.frames(days, prices, actions, index or {}, etf)
        if len(series) < len(days):
            warnings.append("存在缺口、异常或成立时间较短，仅使用末段连续数据")
        if etf and not series[-1]["lots"]:
            warnings.append("最新日无成交，暂不生成新观察")
        elif len(series) >= 61:
            replay.freeze(engine, item, series, meta, datetime.now(BEIJING))
    return item, series, meta, warnings


def report(engine, code):
    item, series, meta, warnings = capture(engine, code)
    now = datetime.now(BEIJING)
    days = market.sessions(now)
    if not days or (series and series[-1]["day"] != days[-1]):
        raise HTTPException(503, "交易日发生变化或日历待核实，请稍后刷新")
    saved = replay.recorded(engine, code, days[-1], now.timestamp())
    history = replay.contiguous(days, saved["close"])
    paper = None
    if len(history) >= 2:
        paper = simulation.compare(history, item, saved["rules"])
        paper["diagnostics"] = simulation.diagnostics(history)
    if len(history) < sum(d in saved["close"] for d in days):
        warnings.append("逐日观察有缺口，暂停跨缺口回放")
    runs = simulation.scenario(series, item)
    if not runs:
        warnings.append("历史情景至少需要 121 个连续交易日")
    latest = history[-1] if history else {}
    return dict(code=code, version=replay.VERSION, capital=int(simulation.CAPITAL),
                etf=item["market"] == "场内 ETF", expected=days[-1], generated=int(now.timestamp()),
                reference=meta["reference"], source=meta["source"], index_source=meta["index_source"],
                observations=len(history), recorded=latest.get("recorded"), paper=paper, scenarios=runs,
                paper_reference=latest.get("reference"), warnings=warnings)


def capture_watch(engine):
    now = datetime.now(BEIJING)
    days = market.sessions(now)
    if not days:
        return
    until = (replay.cutoff(str(now.date()), False) - now).total_seconds()
    rules = trade.trading_day(now.date()) and 0 < until <= 900
    kind = "rules" if rules else "close"
    day = str(now.date()) if rules else days[-1]
    obs = fund_observations.c
    done = sa.select(obs.code).where(obs.day == day, obs.kind == kind, obs.version == replay.VERSION)
    with engine.connect() as conn:
        watch = conn.execute(sa.select(directory).join(fund_watch, directory.c.code == fund_watch.c.code)
                             .where(directory.c.code.not_in(done)).distinct()).mappings().all()
    for item in watch:
        if not supported(item):
            continue
        if rules and datetime.now(BEIJING) >= replay.cutoff(day, False):
            break
        code = item["code"]
        try:
            if rules:
                if item["market"] == "场外基金":
                    snapshot = funds.trade_snapshot(engine, code, valid_at=replay.cutoff(day, False).timestamp())
                    if snapshot:
                        replay.save(engine, code, day, kind, dict(snapshot), datetime.now(BEIJING))
            else:
                capture(engine, code)
        except Exception:
            logger.exception("基金 %s 模拟观察采集失败", code)


async def observe_loop(engine):
    while True:
        try:
            await asyncio.to_thread(capture_watch, engine)
        except Exception:
            logger.exception("模拟观察刷新失败")
        await asyncio.sleep(300)
