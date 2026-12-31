"""Read public Eastmoney fund records as data only. Never execute upstream scripts."""
import html
import json
import re
from datetime import date, datetime
from decimal import Decimal, InvalidOperation

from .sources import BEIJING

CATALOG = "https://fund.eastmoney.com/js/fundcode_search.js"
NAV_URL = "https://api.fund.eastmoney.com/f10/lsjz"
BASE = "https://fundf10.eastmoney.com/"


def market(name, kind):
    if not kind.startswith(("股票型", "混合型", "指数型-股票")) or re.search(
            r"QDII|LOF|港股|恒生|香港|跨境|美股|全球|纳斯达克|标普|日本|日经|后端|REIT|商品|养老目标", name, re.I):
        return ""
    if "沪港深" in name and (not kind.startswith("混合型") or "ETF" in name.upper()):
        return ""
    if "ETF" in name.upper() and "联接" not in name:
        return "场内 ETF" if kind == "指数型-股票" else ""
    return "场外基金"


def qdii(name, kind):
    """Only RMB off-exchange units with a published unit NAV."""
    if not (kind.startswith("QDII-") or kind == "指数型-海外股票"):
        return False
    if re.search(r"LOF|后端|场内|美元|美钞|美汇|现钞|现汇|港币|港元|外币|欧元|英镑|日元|澳元|加元|瑞郎|新加坡元|USD|HKD|EUR", name, re.I):
        return False
    return "ETF" not in name.upper() or "联接" in name


def ledger_only(name, kind):
    """Additional categories admitted through the transaction ledger."""
    if qdii(name, kind):
        return True
    if kind not in ("货币型-普通货币", "债券型-中短债", "指数型-海外股票"):
        return False
    if re.search(r"LOF|REIT|后端|场内|美元|港币|外币|欧元", name, re.I):
        return False
    return "ETF" not in name.upper() or "联接" in name


def nav_only(item):
    """Value these holdings without assuming domestic trading or redemption rules."""
    if qdii(item["name"], item["kind"]):
        return True
    return (item["kind"] == "债券型-中短债" and ledger_only(item["name"], item["kind"])
            and not re.search("QDII|跨境|海外|全球", item["name"], re.I))


def special_calendar(item):
    name = item["name"]
    if re.search("持有|锁定|定开|定期开放|滚动|封闭|港股|QDII", name, re.I):
        return True
    if "沪港深" not in name:
        return False
    # 沪深交易日开放，临时暂停仍以渠道为准。管理人 2026-03-04 公告第 1 页
    # https://www.morganstanleyfunds.com.cn/upload/202603/04/202603040855111549.pdf
    verified = {"026448": "大摩沪港深科技混合A", "026449": "大摩沪港深科技混合C"}
    return not (item.get("kind", "").startswith("混合型") and verified.get(item["code"]) == name)


def catalog(text):
    match = re.fullmatch(r"\s*var\s+r\s*=\s*(\[.*\])\s*;?\s*", text.lstrip("\ufeff"), re.S)
    if not match:
        raise ValueError("基金目录格式异常")
    rows = {}
    for code, initials, name, kind, _ in json.loads(match[1]):
        if not re.fullmatch("[0-9]{6}", code) or not name.strip() or code in rows:
            raise ValueError("基金代码异常")
        rows[code] = dict(code=code, name=name, initials=initials.upper(), kind=kind,
                          market=market(name, kind))
    return list(rows.values())


def clean(value):
    text = html.unescape(re.sub(r"<[^>]+>", " ", value))
    text = " ".join(text.split())
    return "" if text.startswith("---") else text


def fields(table):
    # F10 sometimes omits </td> before the next heading.
    return {clean(key): clean(value) for key, value in re.findall(
        r"<th\b[^>]*>(.*?)</th>\s*<td\b[^>]*>(.*?)(?=</td>|<th\b|</tr>)", table, re.S | re.I)}


def profile(code, text):
    table = next((t for t in re.findall(r"<table\b.*?</table>", text, re.S | re.I)
                  if "基金全称" in t and "基金代码" in t), "")
    info = fields(table)
    if not re.match(code + r"(?![0-9])", info.get("基金代码", "")) or not info.get("基金全称"):
        raise ValueError("档案与基金代码不匹配")
    inception = info.get("成立日期/规模", "").split("/")[0].strip()
    return dict(full_name=info["基金全称"], manager=info.get("基金经理人", ""),
                company=info.get("基金管理人", ""), inception=inception,
                assets=info.get("净资产规模", ""), benchmark=info.get("业绩比较基准", ""),
                target=info.get("跟踪标的", ""), management=info.get("管理费率", ""),
                custody=info.get("托管费率", ""), service=info.get("销售服务费率", ""),
                max_buy=info.get("最高申购费率", "").split("天天基金")[0].strip(),
                max_sell=info.get("最高赎回费率", ""), url=f"{BASE}jbgk_{code}.html",
                fees_url=f"{BASE}jjfl_{code}.html")


def number(raw, positive=False):
    if raw is None or raw in ("", "--", "---"):
        if positive:
            raise ValueError("缺少单位净值")
        return None
    try:
        value = Decimal(str(raw))
    except InvalidOperation as exc:
        raise ValueError("净值格式异常") from exc
    if not value.is_finite() or abs(value) > 1000000 or value.as_tuple().exponent < -12 or (
            positive and value <= 0):
        raise ValueError("净值越界")
    return format(value.normalize(), "f")


def point(day, unit, total, change, source):
    if not "1980-01-01" <= day <= datetime.now(BEIJING).date().isoformat():
        raise ValueError("净值日期异常")
    cumulative = number(total)
    if cumulative is not None and Decimal(cumulative) <= 0:
        raise ValueError("累计净值异常")
    return dict(day=day, unit=number(unit, True), total=cumulative, change=number(change), source=source)


def history(code, text):
    def read(key):
        match = re.search(r"\bvar\s+" + key + r"\s*=\s*([^;]+);", text)
        if not match:
            raise ValueError("缺少历史序列")
        # The chart serializes binary floats such as 3.8628999999999998.
        return json.loads(match[1])
    if read("fS_code") != code:
        raise ValueError("历史净值代码不匹配")
    cumulative = dict(read("Data_ACWorthTrend"))
    rows = {}
    for item in read("Data_netWorthTrend"):
        stamp = item["x"]
        day = datetime.fromtimestamp(stamp / 1000, BEIJING).date().isoformat()
        if day in rows:
            raise ValueError("重复净值日期")
        rows[day] = point(day, item["y"], cumulative.get(stamp), item.get("equityReturn"), "trend")
    if not rows:
        raise ValueError("历史净值为空")
    return rows


def recent(data):
    if data["ErrCode"] != 0 or data["PageIndex"] != 1:
        raise ValueError("近期净值响应异常")
    rows = {}
    for item in data["Data"]["LSJZList"]:
        day = date.fromisoformat(item["FSRQ"]).isoformat()
        if day in rows:
            raise ValueError("重复净值日期")
        rows[day] = point(day, item["DWJZ"], item.get("LJJZ"), item.get("JZZZL"), "lsjz")
    if not rows:
        raise ValueError("近期净值为空")
    return rows


def fees(code, text):
    if not re.search(r"<title>[^<]*\(" + code + r"\)基金费率", text):
        raise ValueError("费率页与基金代码不匹配")
    tables = {}
    for title, body in re.findall(r'<label[^>]*>(申购费率|赎回费率)(?:（前端）)?(?:<a[^>]*></a>)?</label>.*?<table\b[^>]*>(.*?)</table>',
                                  text, re.S | re.I):
        rows = [[clean(cell) for cell in re.findall(r"<td\b[^>]*>(.*?)</td>", row, re.I | re.S)]
                for row in re.findall(r"<tr\b[^>]*>(.*?)</tr>", body, re.I | re.S)]
        tables[title] = [row for row in rows if len(row) == 2 and all(row)]
    return dict(buy=tables.get("申购费率", []), sell=tables.get("赎回费率", []))


def trade_terms(code, text):
    rates = fees(code, text)  # Checks the code in the source title.
    labels = {"申购状态", "赎回状态", "申购起点", "首次购买", "追加购买", "持仓上限",
              "日累计申购限额", "最小赎回份额", "部分赎回最低保留份额", "买入确认日", "卖出确认日"}
    values = {}
    for row in re.findall(r"<tr\b[^>]*>(.*?)</tr>", text, re.I | re.S):
        cells = [clean(v) for v in re.findall(r"<td\b[^>]*>(.*?)</td>", row, re.I | re.S)]
        for key, value in zip(cells[::2], cells[1::2]):
            if key in labels and value:
                if key in values and values[key] != value:
                    raise ValueError("交易条件冲突")
                values[key] = value
    if not {"申购状态", "赎回状态"} <= values.keys():
        raise ValueError("缺少申赎状态")
    return dict(code=code, url=f"{BASE}jjfl_{code}.html", fields=values, **rates)
