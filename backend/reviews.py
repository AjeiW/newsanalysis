"""User constraints and research evidence. Never send a position to a provider."""
import statistics
from calendar import monthrange
from collections import defaultdict
from datetime import datetime
from decimal import Decimal as D
from uuid import uuid4

import sqlalchemy as sa
from fastapi import HTTPException

from . import backtest, funds, holdings, market, replay, trade
from .database import fund_observations, position_lots, position_reviews as reviews
from .sources import BEIJING

VERSION = "constraints-v1"


def refresh(engine, email, code, research=False):
    with engine.connect() as conn:
        lot = conn.scalar(sa.select(position_lots.c.payload).where(
            position_lots.c.email == email, position_lots.c.code == code))
    if not lot:
        raise HTTPException(404, "未找到该持仓")
    if funds.src.nav_only(lot):
        if research:
            raise HTTPException(422, "该基金支持净值估算，交易规则和赎回条件需另行核实")
        funds.sync(engine, code)
        return None
    report = None
    if backtest.supported(lot):
        report = backtest.report(engine, code)
    else:
        market.analyze(engine, code)
    if lot["market"] == "场外基金":
        if research:
            market.portfolio(engine, code)
        funds.trade_snapshot(engine, code)
    return report


def exposure(conn, book, focus):
    """Only compare aligned, frozen sessions and disclosures from the same period."""
    positions = book["positions"]
    series = {}
    sectors, stocks = defaultdict(lambda: D(0)), defaultdict(list)
    filings = {}
    for p in positions:
        code = p["code"]
        obs = fund_observations.c
        point = conn.scalar(sa.select(obs.payload).where(obs.code == code, obs.day == book["expected"],
            obs.kind == "close", obs.version == replay.VERSION, obs.recorded <= book["generated"]))
        if point and len(point["inputs"]) == 61:
            series[code] = point["inputs"]
        if p["etf"]:
            continue
        snapshot = holdings.cached(conn, "holdings:" + code)
        if snapshot and snapshot["payload"]["published"] <= str(datetime.fromtimestamp(book["generated"], BEIJING).date()):
            detail = snapshot["payload"]
            sector = holdings.cached(conn, f"sectors:{code}:" + detail["period"])
            filings[code] = dict(detail, sectors=sector["payload"] if sector else [])
    correlations = []
    risk = {}
    for code, points in series.items():
        returns = [p["factor"] - 1 for p in points[1:]]
        values = [1.0]
        for r in returns:
            values.append(values[-1] * (1 + r))
        risk[code] = round(market.metrics(values)["drawdown"], 4)
        if code != focus and focus in series and [p["day"] for p in points] == [p["day"] for p in series[focus]]:
            try:
                corr = statistics.correlation(returns, [p["factor"]-1 for p in series[focus][1:]])
                correlations.append(dict(code=code, value=round(corr, 3)))
            except statistics.StatisticsError:
                continue
    period = max((v["period"] for v in filings.values()), default=None)
    coverage = D(0)
    if book["complete"] and D(book["value"]) > 0:
        for p in positions:
            code = p["code"]
            filing = filings.get(code)
            if not filing or filing["period"] != period:
                continue
            fraction = D(p["value"]) / D(book["value"])
            if filing["sectors"]:
                coverage += fraction
            for sector in filing["sectors"]:
                sectors[sector["name"]] += fraction * D(str(sector["weight"]))
            for stock in filing["stocks"]:
                stocks[stock["code"]].append((code, stock["name"]))
    shared = [dict(code=k, name=v[0][1], funds=sorted(set(x[0] for x in v)))
              for k, v in stocks.items() if len(set(x[0] for x in v)) > 1]
    industries = [dict(name=name, weight=holdings.money(weight))
                  for name, weight in sorted(sectors.items(), key=lambda pair: -pair[1])[:5]]
    return dict(drawdowns=risk, correlations=correlations, overlap=shared, industries=industries,
                coverage=holdings.money(coverage*100), period=period, filings=filings, series=series)


def check_exit(pos, rules, now):
    checks = []
    for lot in pos["lots"]:
        etf = pos["etf"]
        available = "0" if etf and lot["bought"] == str(now.date()) else lot["shares"]
        order = trade.TradeInput(channel=lot["channel"], side="sell", shares=lot["shares"],
                                 available=available, days=lot.get("held_days"))
        nav = None if not pos["quote"] else dict(day=pos["quote"]["day"], unit=pos["quote"]["price"])
        check = trade.evaluate(lot, order, now, None if etf else rules, nav)
        checks.append(dict(id=lot["id"], **check))
    status = ("有批次受限" if any(x["status"] == "blocked" for x in checks) else
              "待核实" if any(x["status"] == "unknown" for x in checks) else "按当前规则有条件受理")
    return status, checks


def evidence(report):
    if not report:
        return dict(observations=0, scenarios=[], paper=[])
    def summary(section):
        if not section:
            return []
        return [dict(name=x["name"], gain=round(x["gain"], 4), trades=x["trades"],
                     drawdown=round(x["drawdown"], 4), skipped=x["skipped"]) for x in section["results"]]
    runs = report["scenarios"] or []
    return dict(version=report["version"], observations=report["observations"],
                scenarios=summary(runs[-1] if runs else None), paper=summary(report["paper"]),
                holdout_start=runs[-1]["start"] if runs else None, end=report["expected"],
                paper_start=report["paper"]["start"] if report["paper"] else None,
                warnings=report["warnings"])


def assess(book, pos, exposure_data, study, now):
    plan = book["plan"]
    risks, limits, reasons = [], [], []
    if not book["complete"] or not pos.get("weight"):
        limits.append("缺少同日有效估值，无法判断组合权重")
    if not plan:
        limits.append("尚未设置投资期限、用款安排和风险上限")
    else:
        reasons.append(f"投资期限 {plan['months']} 个月，单基金上限 {plan['max_weight']}%")
        if plan["due"] and plan["due"] < str(now.date()):
            limits.append("用款日期已过，请更新计划")
        elif D(book["gap"]) > 0:
            risks.append(f"{plan['due']} 计划用款，当前可用现金缺口 {book['gap']} 元，赎回到账时间待核实")
            year, month = divmod(now.month - 1 + plan["months"], 12)
            target = now.date().replace(year=now.year+year, month=month+1,
                day=min(now.day, monthrange(now.year+year, month+1)[1]))
            if plan["due"] < str(target):
                risks.append("用款早于设定的投资期限，请先核实资金来源和可到账时间")
        if pos.get("over"):
            excess = D(pos["value"]) - D(book["value"]) * D(plan["max_weight"]) / 100
            risks.append(f"该基金占已录入基金市值 {pos['weight']}%，超过个人上限")
            reasons.append(f"按当前基金总市值不变计算，超出上限的市值为 {holdings.money(excess)} 元。"
                           "若资金转出，组合总额会变化，不能直接按此金额赎回。")
        drawdown = exposure_data["drawdowns"].get(pos["code"])
        if drawdown is None:
            limits.append("缺少连续 60 日收益样本")
        else:
            reasons.append(f"该基金近 60 日最大回撤 {drawdown:.2f}%，个人容忍上限 {plan['max_loss']}%")
            if abs(D(str(drawdown))) > D(plan["max_loss"]):
                risks.append("历史回撤幅度超过个人容忍度，需复核风险匹配")
    if exposure_data["overlap"]:
        risks.append("同期披露的重仓股存在重叠，请核查集中度")
    if exposure_data["period"] and (now.date() - datetime.fromisoformat(exposure_data["period"]).date()).days > 135:
        limits.append("行业和持仓披露超过 135 天，需重新核对")
    if study["observations"] < 21 or not study["paper"]:
        limits.append("尚不足一个完整的 20 日观察窗口，不能据此推断策略有效")
    if not study["scenarios"]:
        limits.append("缺少历史留出段对照")
    elif not any(r["trades"] for r in study["scenarios"][:-1]):
        limits.append("两条候选规则在留出段均未成交，无法验证")
    if any(r["skipped"] for r in study["paper"]):
        limits.append("逐日观察存在未能成交的记录，需核实交易限制")
    if not pos["etf"] and "fee" not in pos:
        limits.append("部分批次赎回费待核实")
    if limits:
        action = "暂无法判断买卖方向"
    elif risks:
        action = "优先核查资金与风险约束"
    else:
        action = "继续观察，尚无经验证的交易阈值"
    return dict(action=action, risks=risks, limits=limits, reasons=reasons)


def create(engine, email, code):
    report = refresh(engine, email, code, research=True)
    book = holdings.overview(engine, email)
    pos = next((p for p in book["positions"] if p["code"] == code), None)
    if not pos:
        raise HTTPException(409, "持仓已变化，请刷新")
    now = datetime.fromtimestamp(book["generated"], BEIJING)
    if report and report["expected"] != book["expected"]:
        raise HTTPException(409, "行情日期变化，请重新评估")
    study = evidence(report)
    with engine.begin() as conn:
        rules = funds.latest_terms(conn, code)
        status, checks = check_exit(pos, rules, now)
        data = exposure(conn, book, code)
        verdict = assess(book, pos, data, study, now)
        expires = min(c["expires"] for c in checks)
        record = dict(id=str(uuid4()), version=VERSION, code=code, name=pos["name"], created=book["generated"],
                      cutoff=book["expected"], expires=expires, status=status, checks=checks, study=study,
                      book=book, exposure=data, rules=dict(rules) if rules else None, **verdict)
        conn.execute(reviews.insert().values(email=email, id=record["id"], created=record["created"], payload=record))
    return record


def history(engine, email):
    with engine.connect() as conn:
        rows = conn.scalars(sa.select(reviews.c.payload).where(reviews.c.email == email)
                           .order_by(reviews.c.created.desc(), reviews.c.id.desc()).limit(20))
        return {"items": [{k: r[k] for k in ("id", "name", "code", "created", "action")} for r in rows]}


def past(engine, email, review_id, remove=False):
    where = (reviews.c.email == email, reviews.c.id == review_id)
    with engine.begin() as conn:
        if remove:
            if conn.execute(reviews.delete().where(*where)).rowcount:
                return {"ok": True}
        else:
            record = conn.scalar(sa.select(reviews.c.payload).where(*where))
            if record:
                return record
    raise HTTPException(404, "评估记录不存在")
