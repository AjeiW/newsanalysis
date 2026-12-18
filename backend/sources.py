"""Public quick news and issuer disclosures. No reader credentials are sent upstream."""
import json
import re
from datetime import datetime, timedelta, timezone

from email.utils import parsedate_to_datetime

import httpx

from .news import clean

BEIJING = timezone(timedelta(hours=8))
COLUMNS = {"cninfo_sz": "szse_latest", "cninfo_sh": "sse_latest"}
SOURCES = {"10jqka": "同花顺快讯", "sina": "新浪财经", "cninfo_sz": "巨潮资讯·深市",
           "cninfo_sh": "巨潮资讯·沪市", "eastmoney": "东方财富公告"}
CN_ROOT = "https://static.cninfo.com.cn/"
CN_PATH = re.compile(r"finalpage/(\d{4}-\d{2}-\d{2})/([0-9]{6,20})\.pdf", re.I)
EM_URL = re.compile(r"https://data\.eastmoney\.com/notices/detail/[0-9]{6}/(AN[0-9]{8,32})\.html")


def fetch_page(client, source, page):
    if source == "sina":
        data = client.get("https://zhibo.sina.com.cn/api/zhibo/feed",
            headers={"Referer": "https://finance.sina.com.cn/7x24/"},
            params=dict(zhibo_id=152, page=page, page_size=20, dire="f")).raise_for_status().json()["result"]
        if str(data["status"]["code"]) != "0":
            raise ValueError("Unexpected feed status")
        items = data["data"]["feed"]["list"]
    elif source in COLUMNS:
        data = client.post("https://www.cninfo.com.cn/new/disclosure",
            headers={"Referer": "https://www.cninfo.com.cn/new/commonUrl?url=disclosure/list/notice"},
            data=dict(column=COLUMNS[source], pageNum=page, pageSize=30, sortName="", sortType="",
                      clusterFlag="true" if source == "cninfo_sz" else "false")
        ).raise_for_status().json()
        groups = data.get("classifiedAnnouncements")
        if groups:
            if not isinstance(groups, list) or not all(isinstance(g, list) for g in groups):
                raise ValueError("Invalid announcement groups")
            items = [item for group in groups for item in group]
        else:
            items = data["announcements"]
            if items is None and data.get("hasMore") is False and (page > 1 or data.get("totalRecordNum") == 0):
                items = []
        if not items and (data.get("hasMore") or (page == 1 and data.get("totalRecordNum") != 0)):
            raise ValueError("Unexpected empty announcement list")
    else:
        if source == "10jqka":
            url = "https://news.10jqka.com.cn/tapp/news/push/stock/"
            params = {"page": page, "limit": 60}
            ref = "https://news.10jqka.com.cn/"
        else:
            url = "https://np-anotice-stock.eastmoney.com/api/security/ann"
            params = dict(sr=-1, page_size=50, page_index=page, ann_type="A",
                          client_source="web", f_node=0, s_node=0)
            ref = "https://data.eastmoney.com/notices/"
        data = client.get(url, params=params, headers={"Referer": ref}).raise_for_status().json()
        items = data["data"]["list"]
    if not isinstance(items, list) or (source in ("10jqka", "sina") and page == 1 and not items):
        raise ValueError("Unexpected source list")
    return items


def sina(item):
    text = clean(item["rich_text"])
    title = re.match(r"^【([^】]{2,180})】", text)
    extra = item.get("ext") or {}
    if isinstance(extra, str):
        extra = json.loads(extra)
    stocks = []
    for stock in extra.get("stocks") or []:
        if not isinstance(stock, dict) or stock.get("market") not in ("cn", "hk", "us"):
            continue
        symbol = str(stock.get("symbol") or "")
        code = re.sub(r"^(?:sh|sz|bj)(?=[0-9]{6}$)", "", symbol, flags=re.I)
        if code:
            stocks.append({"code": code, "name": clean(stock.get("key"))})
    stamp = datetime.strptime(item["create_time"], "%Y-%m-%d %H:%M:%S").replace(tzinfo=BEIJING)
    return dict(id=item["id"], title=title[1] if title else text[:90], digest=item["rich_text"],
                stock=stocks, field=item.get("tag"), ctime=int(stamp.timestamp()), url=extra.get("docurl"))


def cninfo(item):
    code = str(item["secCode"])
    name = clean(item["secName"])
    title = clean(item["announcementTitle"])
    path = item["adjunctUrl"]
    parsed = CN_PATH.fullmatch(path)
    if not (re.fullmatch(r"[0-9]{6}", code) and name and title and parsed
            and parsed[2] == str(item["announcementId"])):
        raise ValueError("Invalid disclosure reference")
    return {
        "id": f"{code}|{parsed[2]}", "stock": [{"code": code, "name": name}],
        # A disclosure dated tomorrow can already be visible this evening.
        "title": f"{name}：{title}", "ctime": item.get("storageTime") or item["announcementTime"],
        "url": CN_ROOT + path, "notice_day": parsed[1],
    }


def announcement(item):
    code = item["art_code"]
    if not re.fullmatch(r"AN[0-9]{8,32}", code):
        raise ValueError("Invalid announcement id")
    stocks = [{"code": str(s["stock_code"]), "name": clean(s.get("short_name"))}
              for s in item["codes"] if isinstance(s, dict)
              and re.fullmatch(r"[0-9]{6}", str(s.get("stock_code", "")))]
    if not stocks:
        raise ValueError("Missing stock")
    stamp = item.get("display_time") or item.get("notice_date")
    published = datetime.strptime(stamp[:19], "%Y-%m-%d %H:%M:%S").replace(tzinfo=BEIJING)
    return {
        "id": code, "stock": stocks, "title": item.get("title_ch") or item["title"],
        "ctime": int(published.timestamp()), "notice_day": (item.get("notice_date") or stamp)[:10],
        "url": f"https://data.eastmoney.com/notices/detail/{stocks[0]['code']}/{code}.html",
    }


def cooldown(exc, failures, now):
    delay = min(3600, 120 * 2 ** min(failures - 1, 5))
    message = "来源响应格式异常"
    if isinstance(exc, httpx.HTTPStatusError):
        response = exc.response
        message = f"HTTP {response.status_code}"
        if response.status_code in (403, 429):
            delay = max(delay, 900)
        retry = response.headers.get("retry-after", "")
        if retry:
            try:
                seconds = int(retry) if retry.isdecimal() else int(parsedate_to_datetime(retry).timestamp()) - now
                delay = max(delay, min(seconds, 86400))
            except (ValueError, TypeError, OverflowError, OSError):
                pass
    elif isinstance(exc, httpx.HTTPError):
        message = "来源连接失败或超时"
    return delay, message
