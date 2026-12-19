"""Public daily bars and fund disclosures. Treat upstream JS wrappers as text."""
import math
import re
from datetime import date, datetime
from decimal import Decimal

from .fund_source import BASE, clean, number
from .sources import BEIJING

KLINE = "https://push2his.eastmoney.com/api/qt/stock/kline/get"
F10 = "https://api.fund.eastmoney.com/f10/"


def day(value):
    parsed = date.fromisoformat(value)
    if parsed > datetime.now(BEIJING).date() or parsed.isoformat() != value:
        raise ValueError("日期异常")
    return value


def parse_rows(records, with_amount):
    result = {}
    previous = ""
    for row in records:
        stamp, opening, close, high, low, lots = row[:6]
        prices = list(map(float, (opening, close, high, low)))
        opening, close, high, low = prices
        lots = float(lots)
        amount = float(row[6]) if with_amount else None
        if (not all(map(math.isfinite, prices)) or not 0 < low <= min(opening, close)
                or max(opening, close) > high or not lots.is_integer() or lots < 0 or day(stamp) <= previous
                or (amount is not None and (not math.isfinite(amount) or amount < 0))):
            raise ValueError("行情字段异常")
        result[stamp] = dict(open=opening, close=close, high=high, low=low, lots=int(lots), amount=amount)
        previous = stamp
    if not result:
        raise ValueError("行情为空")
    return result


def bars(symbol, response):
    data = response["data"]
    if response["rc"] or f"{data['market']}.{data['code']}" != symbol:
        raise ValueError("行情与证券不匹配")
    return parse_rows((line.split(",") for line in data["klines"]), True)


def daily(client, symbol, etf):
    def request(adjust):
        url = (f"{KLINE}?secid={symbol}&klt=101&fqt={adjust}&lmt=350&end=20500101"
               "&fields1=f1,f2,f3,f4,f5,f6&fields2=f51,f52,f53,f54,f55,f56,f57,f58,f59,f60,f61")
        return bars(symbol, client.get(url, headers={
            "Referer": "https://quote.eastmoney.com/"}).raise_for_status().json())

    return combine(request(0), request(1) if etf else None)


def tencent(client, symbol, etf):
    market, code = symbol.split(".")
    ticker = {"0": "sz", "1": "sh"}[market] + code

    def request(adjust):
        url = f"https://web.ifzq.gtimg.cn/appstock/app/fqkline/get?param={ticker},day,,,350,{adjust}"
        response = client.get(url, headers={"Referer": "https://gu.qq.com/"}).raise_for_status().json()
        if response["code"] != 0:
            raise ValueError("腾讯行情响应异常")
        # A missing qfqday cannot be substituted with unadjusted day.
        return parse_rows(response["data"][ticker][adjust + "day"], False)

    return combine(request(""), request("qfq") if etf else None)


def combine(raw, adjusted):
    if adjusted is None:
        return {stamp: row["close"] for stamp, row in raw.items()}
    if raw.keys() != adjusted.keys():
        raise ValueError("复权行情缺日")
    for stamp, row in raw.items():
        row["adjusted"] = adjusted[stamp]["close"]
    last = next(reversed(raw))
    if raw[last]["adjusted"] != raw[last]["close"]:
        raise ValueError("复权基点不符")
    return raw


def verify(code, text, title):
    if not re.search(r"<title>[^<]*\(" + code + r"\)" + title, text):
        raise ValueError("档案代码不匹配")


def rows(text, heading):
    table = next((t for t in re.findall(r"<table\b.*?</table>", text, re.S | re.I) if heading in t), "")
    result = []
    for row in re.findall(r"<tr\b[^>]*>(.*?)</tr>", table, re.S | re.I):
        cells = [clean(v) for v in re.findall(r"<td\b[^>]*>(.*?)</td>", row, re.S | re.I)]
        if cells:
            result.append(cells)
    if not result:
        raise ValueError("缺少表格内容")
    return result


def actions(code, text):
    verify(code, text, "基金分红送配")
    events = {}
    for heading, kind, empty in (("每10份分红", "cash", "暂无分红信息"), ("拆分折算日", "ratio", "暂无拆分信息")):
        records = rows(text, heading)
        if len(records) == 1 and records[0][0].startswith(empty):
            continue
        for row in records:
            if kind == "cash":
                stamp = day(row[2])
                match = re.fullmatch(r"每10份派现金([\d.]+)元", row[3])
                if not match:
                    raise ValueError("分红金额缺失")
                value = str(Decimal(number(match[1], True)) / 10)
            else:
                stamp = day(row[1])
                before, after = row[3].split(":")
                value = str(Decimal(number(after, True)) / Decimal(number(before, True)))
            if kind in events.setdefault(stamp, {}):
                raise ValueError("重复权益事件")
            events[stamp][kind] = value
    return events


def weight(value):
    pct = float(number(value))
    if not 0 <= pct <= 100:
        raise ValueError("权重异常")
    return pct


def holdings(code, text):
    section = re.split(r"<h4\b", text, maxsplit=2, flags=re.I)
    if len(section) < 2:
        raise ValueError("缺少持仓报告")
    title, _, table = section[1].partition("</h4>")
    if f"fund.eastmoney.com/{code}.html" not in title:
        raise ValueError("持仓代码不匹配")
    match = re.search(r"截止至：\s*(\d{4}-\d{2}-\d{2})", clean(title))
    if not match:
        raise ValueError("缺少报告期")
    period = day(match[1])
    stocks = []
    for row in rows(table, "股票代码")[:10]:
        if not row[1] or not row[2] or not row[-3].endswith("%"):
            raise ValueError("持仓字段缺失")
        stocks.append(dict(name=row[2], code=row[1], weight=weight(row[-3][:-1])))
    return dict(period=period, stocks=stocks)


def report(code, period, data):
    year = period[:4]
    q = {"03-31": 1, "06-30": 2, "09-30": 3, "12-31": 4}[period[5:]]
    for row in data["Data"]:
        if row["FUNDCODE"] == code and re.search(
                rf"{year}年第[{q}{'一二三四'[q-1]}]季度报告$", row["TITLE"]):
            published = day(row["PUBLISHDATEDesc"])
            if published > period and row["PUBLISHDATE"][:10] == published and row["ID"]:
                return dict(published=published, announcement=row["ID"])
    raise ValueError("未匹配季度报告")


def sectors(code, period, data):
    info = data["Data"]
    if info["FundCode"] != code:
        raise ValueError("行业配置代码不符")
    quarter = next((x for x in info["QuarterInfos"] if x["JZRQ"] == period), None)
    if not quarter:
        raise ValueError("缺少同期行业配置")
    result = []
    for item in quarter["HYPZInfo"]:
        if item["BZDM"] != code or item["FSRQ"] != period or not item["HYMC"]:
            raise ValueError("行业配置报告期不符")
        result.append(dict(name=item["HYMC"], weight=weight(item["ZJZBL"])))
    if not result:
        raise ValueError("无行业配置")
    return sorted(result, key=lambda item: -item["weight"])


def disclosure(client, code):
    text = client.get(BASE + "FundArchivesDatas.aspx", params=dict(
        type="jjcc", code=code, topline=10, year="", month="", rt=0)).raise_for_status().text
    data = holdings(code, text)
    period = data["period"]
    reports = client.get(F10 + "JJGG", params=dict(
        fundCode=code, pageIndex=1, pageSize=30, type=3)).raise_for_status().json()
    data.update(report(code, period, reports))
    return data


def changes(code, text, managers):
    verify(code, text, "基金经理" if managers else "基金资产配置")
    records = rows(text, "起始期" if managers else "股票占净比")
    if managers:
        return [dict(start=day(r[0]), end=r[1] if r[1] == "至今" else day(r[1]), name=r[2])
                for r in records[:3]]
    return [dict(period=day(r[0]), assets=number(r[4].replace(",", ""), True)) for r in records[:4]]
