import hashlib
import logging
import time
from datetime import datetime
from urllib.parse import urlsplit

import httpx
import sqlalchemy as sa

from .database import digests, insert_once, report_meta, reports, source_runs, source_state, users
from .documents import register, register_existing
from .news import classify, clean, priority, same_event, signature
from .sources import BEIJING, COLUMNS, SOURCES, announcement, cninfo, cooldown, fetch_page, sina

logger = logging.getLogger("brief")


def parse_item(item, now, source="10jqka"):
    if not isinstance(item, dict):
        raise ValueError("record")
    if source == "eastmoney":
        item = announcement(item)
    elif source in COLUMNS:
        item = cninfo(item)
    elif source == "sina":
        if str(item.get("is_delete", 0)) == "1":
            return None
        item = sina(item)
    published = int(item["ctime"])
    if published > 10**12:
        published //= 1000
    if not now - 3 * 86400 <= published <= now:
        return None
    raw_title = item.get("title") or ""
    raw_body = item.get("digest") or item.get("short") or ""
    content = clean(raw_body)
    title = clean(raw_title) or content[:60]
    if not title:
        raise ValueError("Empty news")
    stocks = []
    for stock in item.get("stock") or []:
        if not isinstance(stock, dict):
            continue
        code = str(stock.get("stockCode") or stock.get("code") or "").strip()
        name = clean(stock.get("name"))
        if code or name:
            stocks.append({"code": code, "name": name})
    category = classify(title, content, stocks, source in COLUMNS or source == "eastmoney")
    if not category:
        return None
    tags = [clean(f.get("name")) for f in item.get("field") or [] if isinstance(f, dict)]
    tags.extend(clean(item.get("tag")).split(","))
    industry = ",".join(dict.fromkeys(t for t in tags if t))
    url = clean(item.get("url") or item.get("shareUrl"))
    parsed = urlsplit(url)
    if parsed.scheme not in ("http", "https") or not parsed.hostname or parsed.username is not None:
        url = ""
    identity = str(item.get("id") or f"{published}|{url}|{title}")
    score, reasons = priority(category, title, content, stocks)
    return dict(id=hashlib.sha256(f"{source}|{identity}".encode()).hexdigest(),
                source=SOURCES[source], published=published, title=title, content=content or title,
                stocks=stocks, industry=industry, importance=score, url=url,
                category=category, reasons=reasons, notice_day=item.get("notice_day"),
                original={"title": raw_title, "content": raw_body, "notice_day": item.get("notice_day")})


def indexed_reports():
    return sa.select(reports, report_meta.c.category, report_meta.c.reasons,
                     report_meta.c.event_id).join(report_meta, reports.c.id == report_meta.c.report_id)


def _index(conn, row, candidates, document_event=None):
    # Text similarity alone must never hide a follow-up published on a different day.
    category = row["category"]
    event_id = document_event
    if category and not document_event:
        start = int(datetime.fromtimestamp(row["published"], BEIJING)
                    .replace(hour=0, minute=0, second=0, microsecond=0).timestamp())
        if start not in candidates:
            query = indexed_reports().where(reports.c.published.between(start, start + 86399),
                                             report_meta.c.event_id == reports.c.id)
            candidates[start] = [(r["id"], r["category"], signature(r))
                                 for r in conn.execute(query).mappings()]
        key = signature(row)
        event_id = next((rid for rid, group, other in candidates[start]
                         if category == group and same_event(key, other)), row["id"])
        if event_id == row["id"]:
            candidates[start].append((event_id, category, key))
    insert_once(conn, report_meta, dict(report_id=row["id"], event_id=event_id, category=category,
                                       reasons=row["reasons"], original=row["original"]))
    return event_id == row["id"]


def backfill(engine):
    """Index pre-upgrade stories without replacing their IDs, source data or digest links."""
    missing = sa.select(reports).where(~sa.exists().where(report_meta.c.report_id == reports.c.id))
    with engine.begin() as conn:
        candidates = {}
        for result in conn.execute(missing.order_by(reports.c.published, reports.c.id)).mappings().all():
            row = dict(result)
            title, content = row["title"], row["content"]
            row["original"] = dict(title=title, content=content)
            category = classify(title, content, row["stocks"],
                                row["source"] not in (SOURCES["10jqka"], SOURCES["sina"]))
            row["category"] = category
            score, row["reasons"] = priority(category, title, content, row["stocks"]) if category else (0, [])
            conn.execute(reports.update().where(reports.c.id == row["id"]).values(importance=score))
            _index(conn, row, candidates)
    register_existing(engine)


def ingest(engine, items, now, source="10jqka"):
    inserted, rejected, _ = _ingest_page(engine, items, now, source)
    return inserted, rejected


def _ingest_page(engine, items, now, source):
    rows = []
    rejected = 0
    for item in items:
        try:
            row = parse_item(item, now, source)
        except (KeyError, ValueError, TypeError, AttributeError, OverflowError):
            rejected += 1
            continue
        if row:
            rows.append(row)
    inserted = events = 0
    with engine.begin() as conn:
        candidates = {}
        for row in rows:
            if insert_once(conn, reports, {k: row[k] for k in reports.c.keys()}):
                inserted += 1
                event = register(conn, row) if source in COLUMNS or source == "eastmoney" else None
                events += _index(conn, row, candidates, event)
    logger.info("%s received=%d filtered=%d invalid=%d existing=%d grouped=%d events=%d",
                source, len(items), len(items) - rejected - len(rows), rejected,
                len(rows) - inserted, inserted - events, events)
    return inserted, rejected, len(rows) - inserted


PAGE_LIMIT = {"10jqka": 1, "sina": 3, "cninfo_sz": 2, "cninfo_sh": 4, "eastmoney": 5}


def collect(engine, *, scheduled=False):
    if not scheduled:
        backfill(engine)
    with engine.begin() as conn:
        conn.execute(source_runs.delete().where(source_runs.c.started < int(time.time()) - 7 * 86400))
    total = succeeded = attempted = 0
    with httpx.Client(timeout=10, headers={"User-Agent": "Mozilla/5.0"}) as client:
        for source in SOURCES:
            now = int(time.time())
            with engine.begin() as conn:
                insert_once(conn, source_state, {"source": source})
                state = conn.execute(sa.select(source_state).where(source_state.c.source == source)).mappings().one()
            if state["next_try"] > now and (scheduled or state["failures"]):
                continue
            attempted += 1
            received = added = invalid = 0
            head = ""
            coverage = "initial" if not state["head"] else "gap"
            cursor = "announcementId" if source in COLUMNS else ("art_code" if source == "eastmoney" else "id")
            limit = PAGE_LIMIT[source]
            resume = state["resume_page"]
            warning = ""
            try:
                # Always check the head before continuing an interrupted backfill.
                start = max(2, resume - 1) if limit > 2 else max(2, resume)
                for page in [1, *range(start, start + limit - 1)]:
                    items = fetch_page(client, source, page)
                    if not items:
                        if not received:
                            coverage = "empty"
                        break
                    received += len(items)
                    inserted, rejected, existing = _ingest_page(engine, items, int(time.time()), source)
                    added += inserted
                    invalid += rejected
                    total += inserted
                    if rejected == len(items):
                        raise ValueError("All records malformed")
                    ids = [str(i[cursor])[:80] for i in items if isinstance(i, dict) and i.get(cursor)]
                    if page == 1 and ids:
                        head = ids[0]
                    if state["head"] in ids:
                        coverage = "overlap"
                    # Revisit a failed later page even when page one is already in the database.
                    if page >= resume and ((coverage == "overlap" and inserted) or (existing and not inserted)):
                        break
                finished = int(time.time())
                next_page = 1
                if coverage == "gap":
                    warning = "未与上轮重叠，可能漏采"
                    if limit > 1 and items and page < 12 and not (existing and not inserted):
                        head = state["head"]
                        next_page = page + 1
                        warning = "未与上轮重叠，已安排补采"
                update = dict(last_ok=finished, failures=0, message=warning,
                              resume_page=next_page, head=head or state["head"],
                              next_try=finished + (180 if source in ("10jqka", "sina") else 600))
                succeeded += 1
            except (httpx.HTTPError, KeyError, ValueError, TypeError, AttributeError, OverflowError) as exc:
                coverage = "error"
                failures = state["failures"] + 1
                finished = int(time.time())
                delay, message = cooldown(exc, failures, finished)
                update = dict(failures=failures, message=message, next_try=finished + delay,
                              resume_page=max(page, state["resume_page"]))
                logger.warning("采集失败 %s page=%s %s，%s 秒后再试", source, page, message, delay)
            with engine.begin() as conn:
                insert_once(conn, source_runs, dict(source=source, started=now, received=received,
                                                   inserted=added, invalid=invalid, coverage=coverage))
                conn.execute(source_state.update().where(source_state.c.source == source)
                             .values(received=received, inserted=added, **update))
    if attempted and not succeeded and not total:
        raise RuntimeError("本轮可用新闻源均未完成采集")
    return total


def matches(row, user):
    stocks, industries = user["stocks"], user["industries"]
    if not stocks and not industries:
        return True
    if any(keyword in row["industry"] for keyword in industries):
        return True
    return any(key == stock["code"] or key in stock["name"]
               for stock in row["stocks"] for key in stocks)


def today_query(now):
    start = int(now.replace(hour=0, minute=0, second=0, microsecond=0).timestamp())
    return indexed_reports().where(report_meta.c.event_id == reports.c.id,
                                   reports.c.published.between(start, int(now.timestamp())))


def make_digests(engine, now=None):
    now = now or datetime.now(BEIJING)
    day = now.date().isoformat()
    done = sa.select(digests.c.email).where(digests.c.day == day)
    due = sa.select(users).where(users.c.enabled, users.c.remind_at <= now.strftime("%H:%M"),
                                 users.c.email.not_in(done))
    with engine.begin() as conn:
        pending = conn.execute(due).mappings().all()
        if not pending:
            return
        news = conn.execute(today_query(now).order_by(reports.c.importance.desc(),
                            reports.c.published.desc(), reports.c.id.desc())).mappings().all()
        for user in pending:
            selected = [r for r in news if matches(r, user)]
            if selected:
                insert_once(conn, digests, dict(email=user["email"], day=day, count=len(selected),
                            report_id=selected[0]["id"], title=selected[0]["title"]))


if __name__ == "__main__":
    from .database import engine_for
    logging.basicConfig(level=logging.INFO)
    print("Inserted:", collect(engine_for()))
