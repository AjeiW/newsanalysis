"""Long-only, one holding at a time. Research assumptions, never broker instructions."""
from collections import Counter
from datetime import date
from decimal import Decimal as D, ROUND_HALF_UP

from . import market, replay, trade

CAPITAL = D("10000")
COMMISSION = D("0.00025")
IMPACT = D("0.0004")  # half spread 2 bp plus slippage 2 bp per side
ZERO = D(0)


def money(x):
    return x.quantize(D("0.01"), rounding=ROUND_HALF_UP)


def etf_fill(row, cash, shares, previous):
    # The order uses the previous decision. No same-day high/low or closing price for sizing.
    if not row["lots"]:
        return "无成交，跳过"
    price = D(str(row["open"]))
    reference = (D(str(previous["price"])) - D(row["cash"])) / D(row["ratio"])
    if reference <= 0 or abs(price / reference - 1) >= D("0.09"):
        return "开盘偏离参考价至少 9%，保守跳过"
    if shares:
        quantity = shares
        if shares != int(shares):
            return "折算后零碎份额待核实"
    else:
        quantity = min(1000000, int(cash / price / 100) * 100)
    while quantity > 0:
        gross = price * quantity
        commission = max(D(5), money(gross * COMMISSION))
        friction = money(gross * IMPACT)
        if shares or gross + commission + friction <= cash:
            # A daily total cannot establish auction liquidity. Reject impossible fills,
            # but never use the future daily volume to choose the morning order size.
            if quantity > row["lots"] * 100:
                return "委托超过全天成交量"
            if shares and gross <= commission + friction:
                return "卖出金额不足以支付成本"
            return D(quantity), gross, commission, friction, None
        quantity -= 100
    return "不足一手及费用"


def otc_fill(item, row, cash, shares, confirmed, rules):
    """None means a hypothetical scenario. An empty real ledger never implies permission."""
    day = date.fromisoformat(row["day"])
    confirm = trade.advance(day, 1)
    if confirm is None:
        return "确认日期超出日历"
    holding_days = (confirm - confirmed).days if shares else None
    if rules is None:
        rate = D("0.0015") if not shares else D("0.015") if holding_days < 7 else D("0.005")
    else:
        saved = rules.get(row["day"])
        now = replay.cutoff(row["day"], False)
        if not saved or saved["recorded"] >= now.timestamp():
            return "缺少截止前的渠道快照"
        order = (trade.TradeInput(channel="ttfund", side="sell", shares=shares, available=shares,
                                  days=holding_days) if shares else
                 trade.TradeInput(channel="ttfund", side="buy", amount=cash, used=0))
        verdict = trade.evaluate(item, order, now, saved, None)
        if verdict["status"] != "conditional":
            return "渠道未核实或受限"
        field = saved["terms"]["fields"]
        if field.get("卖出确认日" if shares else "买入确认日") != "T+1":
            return "仅模拟 T+1 确认"
        band = verdict["facts"]["赎回费率" if shares else "申购费率"]
        percent = trade.value(band.split("|")[0], "%")
        if percent is None or not 0 <= percent < 100:
            return "费率无法核实"
        rate = percent / 100
    # A subscription specifies cash, a redemption specifies shares. NAV only prices fills.
    price = D(str(row["price"]))
    if shares:
        gross = money(price * shares)
        return shares, gross, money(gross * rate), ZERO, confirm
    fee = money(cash - cash / (1 + rate))
    return money((cash - fee) / price), cash - fee, fee, ZERO, confirm


def simulate(rows, strategy, item, rules=None):
    etf = item["market"] == "场内 ETF"
    cash, shares, distributions, pending = CAPITAL, ZERO, ZERO, ZERO
    fees = friction = gross_sum = ZERO
    confirmed = None
    release = 0
    events, curve, skips = [], [float(CAPITAL)], Counter()
    for i, (previous, row) in enumerate(zip(rows, rows[1:]), start=1):
        if pending and i >= release:
            cash += pending
            pending = ZERO
        # Ex-date rights belong to the overnight owner. Do not spend unverified payouts.
        distributions += shares * D(row["cash"])
        shares *= D(row["ratio"])
        if not etf:
            shares = money(shares)
        target = previous["targets"][strategy]
        if target != bool(shares):
            day = row["day"]
            if previous.get("recorded", 0) >= replay.cutoff(day, etf).timestamp():
                fill = "记录晚于申报时点"
            elif pending:
                fill = "赎回款等待期"
            elif not etf and shares and date.fromisoformat(day) <= confirmed:
                fill = "份额尚未确认"
            elif etf:
                fill = etf_fill(row, cash, shares, previous)
            else:
                known = dict(item, name=previous.get("name", item["name"]))
                fill = otc_fill(known, row, cash, shares, confirmed, rules)
            if isinstance(fill, str):
                skips[fill] += 1
            else:
                qty, gross, fee, impact, confirmed = fill
                if target:
                    cash -= gross + fee + impact
                    shares = qty
                else:
                    shares = ZERO
                    proceeds = gross - fee - impact
                    if etf:
                        cash += proceeds
                    else:
                        pending, release = proceeds, i + 3
                fees += fee
                friction += impact
                gross_sum += gross
                events.append(dict(day=day, signal=previous["day"], recorded=previous.get("recorded"),
                    side="买入" if target else "卖出",
                    price=row["open"] if etf else row["price"], shares=float(qty), fee=float(fee),
                    impact=float(impact), confirm=str(confirmed) if confirmed else None))
        curve.append(float(cash + pending + distributions + shares * D(str(row["price"]))))
    metrics = market.metrics(curve) if len(curve) >= 3 else dict(
        gain=(curve[-1] / curve[0] - 1) * 100, drawdown=min(0, (curve[-1] / curve[0] - 1) * 100))
    return dict(key=strategy, name=replay.STRATEGIES[strategy], **metrics, trades=len(events),
                fees=float(fees), friction=float(friction), turnover=float(gross_sum / CAPITAL * 100),
                skipped=dict(skips), events=events, curve=[(v / float(CAPITAL) - 1) * 100 for v in curve])


def compare(rows, item, rules=None):
    results = [simulate(rows, key, item, rules) for key in replay.STRATEGIES]
    index = None
    if all(p.get("index") for p in rows) and len({p.get("reference") for p in rows}) == 1:
        index = (rows[-1]["index"] / rows[0]["index"] - 1) * 100
    return dict(start=rows[0]["day"], end=rows[-1]["day"], days=len(rows)-1, index=index, results=results)


def scenario(series, item):
    samples = [r for r in series if "targets" in r]
    n = len(samples) - 1
    if n < 60:
        return None
    cuts = (0, n * 3 // 5, n * 4 // 5, n)
    runs = []
    # Fixed candidates, no fitting. Each segment starts flat with the same budget.
    for name, start, end in zip(("开发段", "验证段", "留出段"), cuts, cuts[1:]):
        runs.append(dict(name=name, **compare(samples[start:end+1], item)))
    return runs


def diagnostics(rows):
    """Subsequent fund returns conditional on an observed positive state, not win rates."""
    results = []
    for length in (1, 5, 20):
        returns = []
        for i in range(len(rows) - length):
            if not rows[i]["targets"]["trend"]:
                continue
            factor = 1.0
            for j in range(i + 1, i + length + 1):
                bar = rows[j]
                factor *= (bar["price"] * float(bar["ratio"]) + float(bar["cash"])) / rows[j-1]["price"]
            returns.append((factor - 1) * 100)
        results.append(dict(days=length, count=len(returns),
                            average=sum(returns) / len(returns) if returns else None))
    return results
