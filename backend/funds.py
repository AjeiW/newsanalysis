"""Fund directory, versioned daily NAV and per-account watchlists."""
import asyncio
import logging
import re
import threading
import time
from datetime import datetime, timedelta

import httpx
import sqlalchemy as sa
from fastapi import HTTPException

from . import fund_source as src
from .database import fund_details, fund_navs, fund_trade_rules, fund_watch, funds, insert_once, source_state
from .sources import BEIJING, cooldown

logger = logging.getLogger("brief")
DAY = 86400
HEADERS = {"User-Agent": "Mozilla/5.0", "Referer": src.BASE}
FUND_SOURCES = {"fund_catalog": "天天基金 · 目录", "fund_data": "天天基金 · 档案与净值",
                "fund_rules": "天天基金 · 申赎规则"}
ERRORS = (httpx.HTTPError, ValueError, KeyError, IndexError, TypeError, OverflowError, OSError)
directory_lock = threading.Lock()
sync_lock = threading.Lock()


def reclassify_cached_funds(engine):
    """Upgrade the cached directory without resetting the upstream refresh interval."""
    with engine.begin() as conn:
        rows = conn.execute(sa.select(funds.c.code, funds.c.name, funds.c.kind).where(
            funds.c.market == "", funds.c.name.like("%沪港深%"), funds.c.kind.like("混合型%")))
        codes = [r.code for r in rows if src.market(r.name, r.kind) == "场外基金"]
        if codes:
            conn.execute(funds.update().where(funds.c.code.in_(codes)).values(market="场外基金"))


def ensure_directory(engine):
    now = int(time.time())
    with directory_lock:
        with engine.connect() as conn:
            state = conn.execute(sa.select(source_state).where(
                source_state.c.source == "fund_catalog")).mappings().first()
        if state and state["next_try"] > now:
            if not state["last_ok"]:
                raise HTTPException(503, "基金目录暂不可用，请稍后再试")
            return state
        try:
            with httpx.Client(timeout=8, headers=HEADERS) as client:
                rows = src.catalog(client.get(src.CATALOG).raise_for_status().text)
            if len(rows) < max(1000, (state["received"] if state else 0) * 0.8):
                raise ValueError("目录异常缩减")
            update = dict(last_ok=now, failures=0, next_try=now + DAY, received=len(rows), message="")
        except ERRORS as exc:
            rows = []
            failures = (state["failures"] if state else 0) + 1
            delay, message = cooldown(exc, failures, now)
            update = dict(failures=failures, next_try=now + delay, message=message)
            logger.warning("基金目录更新失败 %s", type(exc).__name__)
        with engine.begin() as conn:
            if rows:
                conn.execute(funds.delete())
                conn.execute(funds.insert(), rows)
            insert_once(conn, source_state, {"source": "fund_catalog"})
            saved = conn.execute(source_state.update().where(source_state.c.source == "fund_catalog")
                                 .values(**update).returning(source_state)).mappings().one()
        if not saved["last_ok"]:
            raise HTTPException(503, "基金目录暂不可用，请稍后再试")
        return saved


def search(engine, email, query, watch):
    state = ensure_directory(engine)
    q = query.strip().upper()
    saved = sa.exists().where(fund_watch.c.email == email, fund_watch.c.code == funds.c.code)
    stmt = sa.select(funds, saved.label("watched"))
    if watch:
        stmt = stmt.where(saved)
    if q:
        if not re.fullmatch(r"[\w .()+\-（）]+", q):
            raise HTTPException(400, "请填写基金代码或简称")
        pattern = "%" + q.replace("_", "!_") + "%"
        stmt = stmt.where(sa.or_(funds.c.code.like(pattern, escape="!"),
                                 sa.func.upper(funds.c.name).like(pattern, escape="!"),
                                 funds.c.initials.like(pattern, escape="!")))
    stmt = stmt.order_by((funds.c.code == q).desc(), (sa.func.upper(funds.c.name) == q).desc(),
                         (funds.c.market != "").desc(), funds.c.code)
    with engine.connect() as conn:
        rows = conn.execute(stmt.limit(51) if not watch else stmt).mappings().all()
    return dict(items=[dict(r, nav_only=src.nav_only(r), qdii=src.qdii(r["name"], r["kind"]),
                            ledger_only=not r["market"] and src.ledger_only(r["name"], r["kind"]))
                       for r in (rows if watch else rows[:50])],
                more=not watch and len(rows) > 50, updated=state["last_ok"], warning=state["message"])


def lookup(engine, code, *, allow_ledger=False):
    if not re.fullmatch("[0-9]{6}", code):
        raise HTTPException(400, "基金代码须为六位数字")
    ensure_directory(engine)
    with engine.connect() as conn:
        row = conn.execute(sa.select(funds).where(funds.c.code == code)).mappings().first()
    if not row:
        raise HTTPException(404, "未找到该基金")
    if not row["market"]:
        if allow_ledger and src.ledger_only(row["name"], row["kind"]):
            return dict(row, market="仅记账")
        raise HTTPException(422, "暂不支持该类型或份额")
    return dict(row)


def set_watch(engine, email, code, enabled):
    if enabled:
        lookup(engine, code)
    with engine.begin() as conn:
        if enabled:
            insert_once(conn, fund_watch, dict(email=email, code=code))
        else:
            conn.execute(fund_watch.delete().where(fund_watch.c.email == email, fund_watch.c.code == code))
    return {"watched": enabled}


def latest(conn, code, start=""):
    query = sa.select(fund_navs).where(fund_navs.c.code == code, fund_navs.c.day >= start
                                       ).order_by(fund_navs.c.day, fund_navs.c.fetched)
    return {r["day"]: r for r in conn.execute(query).mappings()}


def latest_terms(conn, code):
    return conn.execute(sa.select(fund_trade_rules).where(fund_trade_rules.c.code == code)
                        .order_by(fund_trade_rules.c.fetched.desc()).limit(1)).mappings().first()


def save_terms(conn, code, now, terms):
    old = latest_terms(conn, code)
    if old and old["terms"] == terms:
        conn.execute(fund_trade_rules.update().where(fund_trade_rules.c.code == code,
                     fund_trade_rules.c.fetched == old["fetched"]).values(checked=now))
    else:
        insert_once(conn, fund_trade_rules, dict(code=code, fetched=now, checked=now, terms=terms))


def trade_snapshot(engine, code, *, valid_at=None):
    """Reuse a recent detail fetch. Never use a stale snapshot to approve an order."""
    with sync_lock:
        now = int(time.time())
        with engine.connect() as conn:
            old = latest_terms(conn, code)
            if old and old["checked"] <= now and max(now, valid_at or now) - old["checked"] < 900:
                return old
            states = {row["source"]: row for row in conn.execute(sa.select(source_state).where(
                source_state.c.source.in_(("fund_rules", "fund_data")))).mappings()}
        if any(s["next_try"] > now for s in states.values()):
            return old
        try:
            with httpx.Client(timeout=6, headers=HEADERS) as client:
                text = client.get(f"{src.BASE}jjfl_{code}.html").raise_for_status().text
            terms = src.trade_terms(code, text)
            status = dict(last_ok=now, failures=0, next_try=0, message="")
        except ERRORS as exc:
            terms = None
            failures = states.get("fund_rules", {}).get("failures", 0) + 1
            delay, message = cooldown(exc, failures, now)
            status = dict(failures=failures, next_try=now + delay, message=message)
            logger.warning("基金规则 %s %s，%s 秒后再试", code, type(exc).__name__, delay)
        with engine.begin() as conn:
            insert_once(conn, source_state, {"source": "fund_rules"})
            conn.execute(source_state.update().where(source_state.c.source == "fund_rules").values(**status))
            if terms:
                save_terms(conn, code, now, terms)
            return latest_terms(conn, code)


def sync(engine, code):
    # Single worker, with a second cache check for simultaneous detail requests.
    with sync_lock:
        now = int(time.time())
        with engine.begin() as conn:
            insert_once(conn, fund_details, {"code": code})
            state = conn.execute(sa.select(fund_details).where(
                fund_details.c.code == code)).mappings().one()
            if state["next_try"] > now:
                return state
            last = conn.scalar(sa.select(sa.func.max(fund_navs.c.day)).where(fund_navs.c.code == code))
            health = conn.execute(sa.select(source_state).where(
                source_state.c.source == "fund_data")).mappings().first()
            rule_pause = conn.scalar(sa.select(source_state.c.next_try).where(source_state.c.source == "fund_rules"))
        if health and health["next_try"] > now:
            return dict(state, message="基金来源暂停，暂用已缓存数据")
        update, rows, warnings = {}, {}, []
        errors = []
        terms = None
        with httpx.Client(timeout=6, headers=HEADERS) as client:
            if now - state["profile_at"] >= DAY:
                try:
                    info = src.profile(code, client.get(f"{src.BASE}jbgk_{code}.html").raise_for_status().text)
                    try:
                        if rule_pause and rule_pause > now:
                            raise ValueError("规则来源退避中")
                        terms = src.trade_terms(code, client.get(info["fees_url"]).raise_for_status().text)
                        info.update(buy=terms["buy"], sell=terms["sell"])
                    except ERRORS as exc:
                        warnings.append("分档费率未更新")
                        errors.append(exc)
                        for field in ("buy", "sell"):
                            info[field] = state["profile"].get(field, [])
                    update.update(profile=info, profile_at=now if not warnings else state["profile_at"])
                except ERRORS as exc:
                    warnings.append("档案未更新")
                    errors.append(exc)
            recent = {}
            if not limited(errors):
                try:
                    response = client.get(src.NAV_URL, params={"fundCode": code, "pageIndex": 1, "pageSize": 20})
                    recent = src.recent(response.raise_for_status().json())
                    if last and max(recent) < last:
                        raise ValueError("净值日期倒退")
                except ERRORS as exc:
                    recent = {}
                    warnings.append("近期净值未更新")
                    errors.append(exc)
            if not limited(errors) and (not last or now - state["full_at"] >= 7 * DAY or
                                        (recent and last < min(recent))):
                try:
                    url = f"https://fund.eastmoney.com/pingzhongdata/{code}.js"
                    rows = src.history(code, client.get(url).raise_for_status().text)
                    if recent and max(rows) < min(recent):
                        raise ValueError("历史与近期净值未衔接")
                    update["full_at"] = now
                except ERRORS as exc:
                    rows = {}
                    warnings.append("历史回补未完成")
                    errors.append(exc)
            rows.update(recent)
        if rows:
            update["checked_at"] = now
        delay = 3600
        health_update = dict(failures=0, next_try=0, message="", last_ok=now)
        if errors:
            failures = (health["failures"] if health else 0) + 1
            delay = max(600, *(cooldown(e, failures, now)[0] for e in errors))
            # A bad file affects only that fund. Repeated transport failures affect the provider.
            network = any(isinstance(e, httpx.HTTPError) and (
                not isinstance(e, httpx.HTTPStatusError) or e.response.status_code >= 500) for e in errors)
            paused = limited(errors) or (network and (failures >= 3 or (health and health["next_try"])))
            health_update = dict(failures=failures if network or paused else 0,
                                 next_try=now + delay if paused else 0,
                                 message="基金来源暂时暂停" if paused else "")
            logger.warning("基金 %s %s %s", code, "，".join(warnings), type(errors[-1]).__name__)
        update.update(message="，".join(warnings), next_try=now + delay)
        with engine.begin() as conn:
            if terms:
                save_terms(conn, code, now, terms)
                conn.execute(source_state.update().where(source_state.c.source == "fund_rules")
                             .values(last_ok=now, failures=0, next_try=0, message=""))
            insert_once(conn, source_state, {"source": "fund_data"})
            conn.execute(source_state.update().where(source_state.c.source == "fund_data")
                         .values(**health_update))
            if rows:
                previous = latest(conn, code, min(rows))
                changes = []
                for day, item in rows.items():
                    old = previous.get(day)
                    if old:
                        for key in ("total", "change"):
                            if item[key] is None:
                                item[key] = old[key]
                        if all(old[key] == item[key] for key in ("unit", "total", "change")):
                            continue
                    changes.append(dict(code=code, fetched=now, **item))
                if changes:
                    conn.execute(fund_navs.insert(), changes)
            conn.execute(fund_details.update().where(fund_details.c.code == code).values(**update))
        return dict(state, **update)


def limited(errors):
    return any(isinstance(e, httpx.HTTPStatusError) and e.response.status_code in (403, 429, 503)
               for e in errors)


def detail(engine, code, email):
    item = lookup(engine, code)
    state = sync(engine, code)
    with engine.connect() as conn:
        rows = list(latest(conn, code).values())
        watched = conn.scalar(sa.select(fund_watch.c.code).where(
            fund_watch.c.code == code, fund_watch.c.email == email)) is not None
    if not rows and not state["profile"]:
        raise HTTPException(503, "基金数据源暂不可用，请稍后重试")
    warning = state["message"]
    if rows and rows[-1]["day"] < (datetime.now(BEIJING).date() - timedelta(days=7)).isoformat():
        warning = (warning + " 净值已超过 7 天未更新").strip()
    return dict(**item, watched=watched, profile=state["profile"], updated=state["checked_at"],
                profile_at=state["profile_at"], warning=warning, source="天天基金",
                navs=[dict(r) for r in rows])


def refresh_watch(engine):
    with engine.connect() as conn:
        query = sa.select(fund_watch.c.code).distinct().join(funds, funds.c.code == fund_watch.c.code
            ).outerjoin(fund_details, fund_details.c.code == fund_watch.c.code).where(
                funds.c.market != "", sa.or_(fund_details.c.next_try.is_(None),
                                              fund_details.c.next_try <= int(time.time())))
        codes = conn.scalars(query.limit(10)).all()
    if codes:
        ensure_directory(engine)
    for code in codes:
        sync(engine, code)
        time.sleep(1)


async def fund_loop(engine):
    while True:
        try:
            await asyncio.to_thread(refresh_watch, engine)
        except Exception:
            logger.exception("自选基金刷新失败")
        await asyncio.sleep(300)
