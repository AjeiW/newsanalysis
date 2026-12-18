"""Local news rules. Categories are stable API keys; scores express news priority only."""
import re
import unicodedata
from html import unescape

CATEGORIES = {
    "financials": ("财报", 65),
    "forecast": ("业绩预告", 70),
    "company": ("公司公告", 40),
    "business": ("企业动态", 40),
    "industry": ("行业动态", 35),
    "macro": ("宏观政策", 55),
    "market": ("市场行情", 25),
}

ADVERTISEMENT = re.compile("扫码|加群|免费领[取券]|限时抢购|点击领取|开户有礼|荐股群|稳赚不赔|付费解锁")
ROUTINE = re.compile(
    "法律意见书|见证意见|核查意见|股东[大会]{1,2}(?:通知|会议资料|决议)|"
    "董事会第.{1,6}次会议决议|董事会换届|聘任|股东会会议|独立董事述职|辞职|"
    "办公地址|变更持续督导|闲置募集资金|投资者(?:关系)?活动(?:关系)?记录|"
    "权益分派实施公告|独立财务顾问报告|表决权的公告|网上路演|监事会决议"
)
FORECAST = re.compile("业绩预告|预计.{0,16}(?:净利|扭亏|盈利|亏损)|业绩预[增减亏盈]|预盈|预亏|预增|预减")
FINANCIALS = re.compile(
    "财报|业绩快报|[一二三四]季报|年报|中报|年度报告|季度报告|半年度报告|"
    "净利[润]?|毛利率|营业收入|营收|每股收益|扭亏"
)
MACRO = re.compile(
    r"央行|美联储|财政部|发改委|证监会|金融监管总局|国常会|货币政策|财政政策|"
    r"国务院.{0,12}(?:印发|出台|发布)|降[准息]|加息|关税|社融|逆回购|"
    r"国内生产总值|居民消费价格|工业增加值|经济增速|经济同比|中央(?:经济|农村)工作会议|进出口总值|非农就业|GDP|CPI|PPI|PMI|LPR",
    re.I,
)
MARKET = re.compile(
    "板块|涨停|跌停|涨幅|跌幅|收涨|收跌|开盘|收盘|A股|港股|美股|沪指|沪深|"
    "深成指|创业板指|恒生指|科创50|上证|纳指|标普|道指|指数|期货|期金|期银|国债收益率|"
    "汇率|离岸人民币|现货黄金|国际油价|北向资金|南向资金|ETF|成交额|融资余额|股市|主力资金|银行理财"
)
COMPANY = re.compile(
    "公司公告|披露|回购|分红|增持|减持|停牌|复牌|退市|立案|澄清|问询函|资产出售|"
    "重组|并购|收购|定增|增发|转债|股权|股份转让|控制权|实际控制人|控股股东|"
    "重大合同|中标|担保|诉讼|判决款|债务|违约|异常波动|风险提示|发行股票|破产|拟投资|上市申请|"
    "成立子公司|临床试验申请|药品注册|警示函|战略合作|签署.{0,12}协议"
)
INDUSTRY = re.compile(
    "产业|行业|供应链|产能|扩产|减产|投产|量产|产量|销量|出货|订单|涨价|降价|"
    "市场份额|市场规模|销售额|芯片|半导体|人工智能|机器人|新能源|光伏|锂电|"
    "算力|液冷|光模块|油田|宅地|私募基金|AI推理|大模型|交易量|原油|房地产|汽车|稀土|储能|航运|煤炭|钢铁|融资|IPO"
)
MAJOR = re.compile("退市|终止上市|破产|违约|重组|并购|立案|重大合同|重大资产|控制权变更|降准|降息|加息|扭亏|预亏|风险警示")
FIGURE = re.compile(r"\d+(?:\.\d+)?\s*(?:[%％]|亿|万元|万股|基点|个百分点)")


def clean(value):
    if not isinstance(value, str):
        return ""
    text = re.sub(r"<(script|style)\b[^>]*>.*?</\1>", " ", value, flags=re.I | re.S)
    text = re.sub(r"</?[a-zA-Z][^>]*>", "", text)
    return " ".join(unescape(text).replace("\u200b", "").replace("\x00", "").split())


def classify(title, content, stocks, disclosure=False):
    if not title or ADVERTISEMENT.search(title + content) or ROUTINE.search(title):
        return ""
    if FORECAST.search(title):
        return "forecast"
    if FINANCIALS.search(title):
        return "financials"
    if disclosure:
        return "company" if COMPANY.search(title) else ""
    if COMPANY.search(title) and re.search("公告称|发布公告|公告显示|公司公告", title + content[:80]):
        return "company"
    if COMPANY.search(title) and stocks and "板块" not in title:
        return "business"
    if MACRO.search(title):
        return "macro"
    if MARKET.search(title):
        return "market"
    if COMPANY.search(title):
        return "business"
    if INDUSTRY.search(title):
        return "industry"
    if stocks and re.search("推出|签署|签订|获批|合作|项目|公告|回应|投资|获准|获证", title):
        return "business"
    if stocks and FINANCIALS.search(content[:180]):
        return "financials"
    return ""


def priority(category, title, content, stocks):
    label, base = CATEGORIES[category]
    reasons = [label]
    if MAJOR.search(title):
        base += 30
        reasons.append("重大事件")
    if FIGURE.search(title + content[:300]):
        base += 10
        reasons.append("量化数据")
    if any(stock["code"] for stock in stocks):
        base += 5
        reasons.append("关联证券")
    if re.search("更正|修正|撤销|终止|取消", title):
        base += 10
        reasons.append("事项变更")
    return min(100, base), reasons


def signature(row):
    """Only remove presentation differences, preserving event direction and numbers."""
    title = unicodedata.normalize("NFKC", row["title"]).lower()
    title = re.sub(r"^(?:【[^】]{1,8}】|快讯[:：])", "", title)
    codes = frozenset(s["code"] for s in row["stocks"] if s["code"])
    if len(codes) == 1:
        for stock in row["stocks"]:
            if stock["name"]:
                title = title.removeprefix(stock["name"].lower() + ":")
    title = re.sub(r"关于|的公告$|公告称|发布公告|人民币|同比增长|同比上升",
                   lambda m: "同比增" if m[0].startswith("同比") else "", title)
    key = re.sub(r"[^\w%+.\-]", "", title)
    numbers = re.findall(r"[+-]?\d+(?:\.\d+)?(?:%|亿|万)?", key)
    changes = re.findall(r"更正|修正|修订|终止|取消|拟|完成|进展|增持|减持|同比增|增长|下降|下滑|"
                         r"扭亏|预亏|亏损|摘要|否认|未|不|传闻|澄清|批准|驳回|撤回", key)
    return codes, key, numbers, changes


def same_event(left, right):
    codes, title, numbers, changes = left
    other_codes, other, other_numbers, other_changes = right
    if codes != other_codes or numbers != other_numbers or changes != other_changes:
        return False
    if min(len(title), len(other)) < 8:
        return False
    if title == other:
        return True
    # Near matches need a single shared security and a long, highly similar headline.
    if len(codes) != 1 or min(len(title), len(other)) < 14:
        return False
    a = set(zip(title, title[1:]))
    b = set(zip(other, other[1:]))
    return 2 * len(a & b) >= 0.90 * (len(a) + len(b))
