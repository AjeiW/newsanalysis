"""Persistent, resumable announcement text jobs. Network and PDF work stay outside transactions."""
import argparse
import hashlib
import json
import logging
import os
import re
import subprocess
import sys
import time
import unicodedata
from datetime import datetime
from pathlib import Path

import httpx
import sqlalchemy as sa

from .database import document_refs, documents, insert_once, report_meta, reports, source_state
from .sources import BEIJING, CN_PATH, CN_ROOT, EM_URL, SOURCES, cooldown

logger = logging.getLogger("brief")
MAX_BYTES = 32 * 1024 * 1024
LEASE = 240
WORKER = Path(__file__).with_name("pdf_extract.py").resolve()
DOCUMENT_SOURCES = {"pdf": "巨潮资讯 · PDF 原件", "publisher": "东方财富 · 公告正文"}
FAILURE_LIMIT = 3


class Unreadable(Exception):
    """A safe explanation for a document that could not be completely read."""


def register(conn, row):
    """Share only identical filings, never a fuzzy news-event match."""
    url = row["url"]
    em = EM_URL.fullmatch(url)
    cn = CN_PATH.fullmatch(url[len(CN_ROOT):]) if url.startswith(CN_ROOT) else None
    if not (cn or em):
        return
    day = cn[1] if cn else row.get("notice_day") or datetime.fromtimestamp(row["published"], BEIJING).date().isoformat()
    title = unicodedata.normalize("NFKC", row["title"])
    stocks = row["stocks"]
    issuer, separator, body = title.partition(":")
    primary = [s for s in stocks if unicodedata.normalize("NFKC", s["name"]) == issuer]
    # Eastmoney can list the convertible bond or B share before its issuer's A share.
    if separator and len(primary) == 1 and all(
            s in primary or re.search(r"转债|B股?$", s["name"], re.I) for s in stocks):
        title = body
        codes = [primary[0]["code"]]
    else:
        codes = sorted(s["code"] for s in stocks if s["code"])
    title = re.sub(r"\s+", "", title)
    key = hashlib.sha256(f"{day}|{codes}|{title}".encode()).hexdigest()
    field, value = ("pdf_url", url) if cn else ("em_code", em[1])
    values = {field: value, "priority": row["importance"], "published": row["published"]}
    if not insert_once(conn, documents, dict(id=key, **values)):
        doc = conn.execute(sa.select(documents.c.pdf_url, documents.c.em_code, documents.c.kind,
                                    documents.c.status).where(documents.c.id == key)).mappings().one()
        if doc[field] and doc[field] != value:
            # Two distinct attachments from one source cannot overwrite each other.
            key = row["id"]
            insert_once(conn, documents, dict(id=key, **values))
        elif not doc[field]:
            update = {field: value}
            if cn or doc["status"] in ("failed", "partial", "retry"):
                update.update(status="queued", attempts=0, next_try=0, message="")
            conn.execute(documents.update().where(documents.c.id == key).values(**update))
    # A filing submitted the previous evening may be dated at midnight by the other publisher.
    # Only an exact document match may suppress a second event across that boundary.
    event = conn.scalar(sa.select(report_meta.c.event_id).join(
        document_refs, document_refs.c.report_id == report_meta.c.report_id
    ).where(document_refs.c.document_id == key, report_meta.c.event_id.is_not(None)).limit(1))
    if event:
        existing = conn.scalar(sa.select(reports.c.stocks).where(reports.c.id == event))
        extra = [s for s in stocks if s["code"] not in {v["code"] for v in existing}]
        if extra:
            conn.execute(reports.update().where(reports.c.id == event).values(stocks=existing + extra))
    insert_once(conn, document_refs, dict(report_id=row["id"], document_id=key))
    return event


def register_existing(engine):
    old = sa.select(reports).where(
        reports.c.source.in_([SOURCES[k] for k in ("eastmoney", "cninfo_sz", "cninfo_sh")]),
        ~sa.exists().where(document_refs.c.report_id == reports.c.id))
    with engine.begin() as conn:
        for row in conn.execute(old).mappings().all():
            register(conn, row)


def download(client, url):
    # Accept only the source's attachment paths. Never follow redirects or arbitrary upstream URLs.
    if not url.startswith(CN_ROOT) or not CN_PATH.fullmatch(url[len(CN_ROOT):]):
        raise Unreadable("公告附件地址无效")
    start = time.monotonic()
    with client.stream("GET", url, follow_redirects=False, headers={"Accept-Encoding": "identity"}) as response:
        response.raise_for_status()
        if int(response.headers.get("content-length", 0)) > MAX_BYTES:
            raise Unreadable("附件超过 32 MB，请查阅原件")
        raw = bytearray()
        for chunk in response.iter_bytes(chunk_size=65536):
            if len(raw) + len(chunk) > MAX_BYTES:
                raise Unreadable("附件超过 32 MB，请查阅原件")
            if time.monotonic() - start > 35:
                raise Unreadable("公告附件下载超时")
            raw.extend(chunk)
    if not raw.startswith(b"%PDF-") or b"%%EOF" not in raw[-2048:]:
        raise Unreadable("来源未返回完整 PDF")
    return bytes(raw)


def extract_pdf(raw):
    env = {k: v for k, v in os.environ.items() if k.upper() in
           {"PATH", "PYTHONPATH", "SYSTEMROOT", "WINDIR", "TEMP", "TMP", "LANG", "HOME", "USERPROFILE"}}
    env["PYTHONUTF8"] = "1"
    try:
        result = subprocess.run([sys.executable, str(WORKER)], input=raw, capture_output=True,
                                timeout=110, env=env, check=True)
        decoded = json.loads(result.stdout)
    except (OSError, subprocess.SubprocessError, ValueError) as exc:
        raise Unreadable("无法解析 PDF，可能加密、损坏或超出处理限制") from exc
    if not any(decoded["pages"]):
        raise Unreadable("未识别到正文，请查阅原件或检查 OCR 依赖")
    return dict(kind="pdf", parser_version="pdf-1", checksum=hashlib.sha256(raw).hexdigest(), **decoded)


def publisher_text(client, code):
    """Eastmoney's page_size counts text fragments, not physical PDF pages."""
    if not re.fullmatch(r"AN[0-9]{8,32}", code):
        raise Unreadable("公告编号无效")
    chunks = []
    expected = None
    started = time.monotonic()
    while True:
        if chunks:
            time.sleep(0.4)
        response = client.get("https://np-cnotice-stock.eastmoney.com/api/content/ann",
                              params={"art_code": code, "client_source": "web", "page_index": len(chunks) + 1},
                              headers={"Referer": "https://data.eastmoney.com/"})
        data = response.raise_for_status().json()["data"]
        chunk = data["notice_content"]
        count = int(data["page_size"])
        if (data["art_code"] != code or not isinstance(chunk, str) or not chunk.strip()
                or len(chunk) > 20000 or chunk in chunks or not 1 <= count <= 64
                or (expected is not None and count != expected) or time.monotonic() - started > 60):
            raise Unreadable("来源正文分段不完整，请查阅原件")
        expected = count
        chunks.append(chunk)
        if len(chunks) == count:
            text = "".join(chunks).replace("\x00", "").replace("\x0c", "\n").strip()
            if not text:
                raise Unreadable("来源正文为空")
            return dict(kind="publisher", parser_version="publisher-1",
                        pages=[text[i:i + 3500] for i in range(0, len(text), 3500)],
                        checksum=hashlib.sha256(text.encode()).hexdigest(), ocr_pages=[])


def record_result(engine, source, error=None):
    """Track each document endpoint independently, including failed primary downloads."""
    now = int(time.time())
    status = error.response.status_code if isinstance(error, httpx.HTTPStatusError) else None
    immediate = status in (403, 429, 503)
    transient = isinstance(error, httpx.HTTPError) and (
        status is None or status == 408 or status >= 500)
    with engine.begin() as conn:
        insert_once(conn, source_state, {"source": source})
        row = source_state.update().where(source_state.c.source == source)
        if not (immediate or transient):
            # A missing or malformed individual file is not an endpoint outage.
            values = dict(failures=0, next_try=0, message="")
            if error is None:
                values["last_ok"] = now
            conn.execute(row.values(**values))
            return
        failures, previous = conn.execute(row.values(failures=source_state.c.failures + 1)
            .returning(source_state.c.failures, source_state.c.next_try)).one()
        if not immediate and not previous and failures < FAILURE_LIMIT:
            return
        delay, reason = cooldown(error, failures if immediate else 1, now)
        exponent = min(4, max(0, failures - FAILURE_LIMIT))
        delay = max(delay, min(3600, 300 * 2 ** exponent))
        message = f"{reason}，连续失败 {failures} 次，已暂停该来源"
        conn.execute(row.values(message=message, next_try=now + delay))
    logger.warning("%s %s，连续失败 %d 次，%d 秒后试探恢复", DOCUMENT_SOURCES[source],
                   type(error).__name__, failures, delay)


def read_document(client, job, record):
    result = None
    if job["pdf_url"]:
        try:
            result = extract_pdf(download(client, job["pdf_url"]))
        except (httpx.HTTPError, Unreadable, ValueError) as exc:
            record("pdf", exc)
            if not job["em_code"]:
                raise
        else:
            record("pdf")
            if all(result["pages"]) or not job["em_code"]:
                return result
    try:
        text = publisher_text(client, job["em_code"])
    except (httpx.HTTPError, Unreadable, KeyError, ValueError, TypeError, IndexError) as exc:
        record("publisher", exc)
        if result:
            return result
        raise
    record("publisher")
    return text


def process_next(engine, client):
    """Claim one ready job. The attempt and lease protect against stale worker writes."""
    now = int(time.time())
    due = sa.and_(documents.c.status.in_(("queued", "retry", "processing")), documents.c.next_try <= now)
    with engine.begin() as conn:
        paused = set(conn.scalars(sa.select(source_state.c.source).where(
            source_state.c.source.in_(tuple(DOCUMENT_SOURCES)), source_state.c.next_try > now)))
        if "pdf" in paused:
            due = sa.and_(due, documents.c.em_code != "")
        if "publisher" in paused:
            due = sa.and_(due, documents.c.pdf_url != "")
        if len(paused) == 2:
            return False
        target = sa.select(documents.c.id).where(due).order_by(
            documents.c.priority.desc(), documents.c.published.desc(), documents.c.id).limit(1)
        job = conn.execute(documents.update().where(documents.c.id == target.scalar_subquery(), due)
                           .values(status="processing", attempts=documents.c.attempts + 1, next_try=now + LEASE)
                           .returning(documents)).mappings().first()
    if not job:
        return False
    inputs = dict(job)
    if "pdf" in paused:
        inputs["pdf_url"] = ""
    if "publisher" in paused:
        inputs["em_code"] = ""
    try:
        update = read_document(client, inputs, lambda source, error=None: record_result(engine, source, error))
        missing = update["pages"].count("")
        update.update(status="partial" if missing else "ready",
                      next_try=int(time.time()) + 300 if missing else 0,
                      message=f"有 {missing} 页未能识别，请对照原件" if missing else "")
    except (Unreadable, httpx.HTTPError, KeyError, ValueError, TypeError, IndexError) as exc:
        attempt = job["attempts"]
        message = str(exc) if isinstance(exc, Unreadable) else "来源暂时无法提供完整正文"
        logger.warning("document=%s attempt=%s error=%s", job["id"], attempt, type(exc).__name__)
        update = dict(status="retry" if attempt < 3 else "failed", message=message,
                      next_try=int(time.time()) + (300 if attempt == 1 else 1800))
    with engine.begin() as conn:
        conn.execute(documents.update().where(
            documents.c.id == job["id"], documents.c.status == "processing",
            documents.c.attempts == job["attempts"], documents.c.next_try == job["next_try"]
        ).values(**update))
    return True


def document_for(conn, report_id):
    return conn.execute(sa.select(documents).join(document_refs).where(
        document_refs.c.report_id == report_id)).mappings().first()


def describe(conn, doc):
    status, next_try = doc["status"], doc["next_try"]
    if status in ("queued", "retry"):
        # Only defer the reader if every available route is paused. Leave the job untouched.
        routes = [key for key, field in (("pdf", "pdf_url"), ("publisher", "em_code")) if doc[field]]
        paused = conn.scalars(sa.select(source_state.c.next_try).where(
            source_state.c.source.in_(routes), source_state.c.next_try > int(time.time()))).all()
        if paused and len(paused) == len(routes):
            status, next_try = "retry", max(next_try, min(paused))
    return dict(status=status, kind=doc["kind"], pdf_url=doc["pdf_url"],
                parser_version=doc["parser_version"],
                page_count=len(doc["pages"]), ocr_pages=doc["ocr_pages"], checksum=doc["checksum"],
                missing_pages=[i for i, page in enumerate(doc["pages"], 1) if not page],
                message=doc["message"], next_try=next_try if status in ("retry", "failed", "partial") else 0)


if __name__ == "__main__":
    from .database import engine_for
    parser = argparse.ArgumentParser()
    parser.add_argument("--limit", type=int, default=5)
    args = parser.parse_args()
    db = engine_for()
    register_existing(db)
    with httpx.Client(timeout=12) as http:
        for n in range(args.limit):
            if not process_next(db, http):
                break
            print("Processed:", n + 1)
            time.sleep(1)
