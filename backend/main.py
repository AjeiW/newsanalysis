import asyncio
import hashlib
import hmac
import logging
import os
import secrets
import smtplib
import ssl
import sys
import time
from contextlib import asynccontextmanager
from datetime import datetime
from email.message import EmailMessage
from uuid import UUID

import httpx
import sqlalchemy as sa
from fastapi import Depends, FastAPI, HTTPException, Query
from fastapi.responses import JSONResponse
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from pydantic import BaseModel, Field, field_validator

from .collector import BEIJING, backfill, collect, indexed_reports, make_digests, matches, today_query
from .database import (codes, devices, digests, documents, engine_for, insert_once, receipts,
                       report_meta, reports, sessions, source_runs, source_state, users)
from .documents import DOCUMENT_SOURCES, describe, document_for, process_next
from . import backtest, earnings, funds, holdings, ledger, market, reviews, trade
from .news import CATEGORIES
from .push import notify
from .sources import SOURCES

logger = logging.getLogger("uvicorn.error")


class Address(BaseModel):
    email: str = Field(max_length=254, pattern=r"^[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\.[a-zA-Z]{2,}$")

    @field_validator("email")
    @classmethod
    def normalize(cls, value):
        return value.lower()


class Login(Address):
    code: str = Field(pattern=r"^[0-9]{6}$")
    installation: UUID


class Device(BaseModel):
    token: str = Field(min_length=20, max_length=4096)


class Preferences(BaseModel):
    stocks: list[str] = Field(max_length=100)
    industries: list[str] = Field(max_length=30)
    enabled: bool
    remind_at: str = Field(pattern=r"^([01]\d|2[0-3]):[0-5]\d$")

    @field_validator("stocks", "industries")
    @classmethod
    def normalize(cls, values):
        if any(len(v) > 32 for v in values):
            raise ValueError("自选关键词过长")
        return list(dict.fromkeys(v.strip() for v in values if v.strip()))


def send_code(email, code):
    if os.getenv("BRIEF_DEV") == "1":
        if not sys.stdout or not sys.stdout.isatty():
            raise OSError("开发验证码需要交互式控制台")
        print(f"本机开发验证码  {email}  {code}", flush=True)
        return
    message = EmailMessage()
    message["From"] = os.environ["SMTP_USER"]
    message["To"] = email
    message["Subject"] = "财报速递登录验证码"
    message.set_content(f"验证码为 {code}，5 分钟内有效。")
    with smtplib.SMTP_SSL(os.environ["SMTP_HOST"], int(os.getenv("SMTP_PORT", "465")),
                          context=ssl.create_default_context(), timeout=10) as mail:
        mail.login(os.environ["SMTP_USER"], os.environ["SMTP_PASSWORD"])
        mail.send_message(message)


async def document_loop(engine):
    with httpx.Client(timeout=12) as client:
        while True:
            try:
                worked = await asyncio.to_thread(process_next, engine, client)
            except Exception:
                logger.exception("公告解析任务失败")
                worked = False
            await asyncio.sleep(2 if worked else 5)


async def collect_loop(engine):
    while True:
        try:
            await asyncio.to_thread(collect, engine, scheduled=True)
        except Exception:
            logger.exception("新闻采集失败")
        await asyncio.sleep(60)


async def schedule(engine):
    while True:
        try:
            await asyncio.to_thread(make_digests, engine)
            if os.getenv("GOOGLE_APPLICATION_CREDENTIALS"):
                await asyncio.to_thread(notify, engine)
        except Exception:
            logger.exception("每日提醒生成失败")
        await asyncio.sleep(60)


def create_app(engine=None, deliver=send_code, *, jobs=True, docs=True):
    owns_engine = engine is None
    engine = engine if engine is not None else engine_for()
    funds.reclassify_cached_funds(engine)
    backfill(engine)
    secret = os.getenv("OTP_SECRET", "").encode() or secrets.token_bytes(32)

    @asynccontextmanager
    async def lifespan(app):
        tasks = [asyncio.create_task(loop(engine)) for loop in
                 (schedule, collect_loop, document_loop, funds.fund_loop, backtest.observe_loop,
                  earnings.refresh_loop)] if jobs else []
        app.state.workers = tasks
        try:
            yield
        finally:
            for task in tasks:
                task.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)
            if owns_engine:
                engine.dispose()

    app = FastAPI(title="财报速递", version="0.8.8", lifespan=lifespan,
                  openapi_url="/openapi.json" if docs else None)
    app.state.workers = []
    prefix = "/api/v1"

    @app.get(prefix + "/health")
    def health():
        workers = app.state.workers
        ready = (not jobs or bool(workers)) and not any(task.done() for task in workers)
        try:
            with engine.connect() as conn:
                conn.execute(sa.select(users.c.email).limit(0))
        except sa.exc.SQLAlchemyError:
            ready = False
        return JSONResponse({"service": "brief", "api": 1, "status": "ok" if ready else "unavailable"},
                            status_code=200 if ready else 503, headers={"Cache-Control": "no-store"})

    def authenticate(auth: HTTPAuthorizationCredentials = Depends(HTTPBearer(auto_error=False))):
        if auth:
            digest = hashlib.sha256(auth.credentials.encode()).hexdigest()
            with engine.connect() as conn:
                session = conn.execute(sa.select(sessions).where(
                    sessions.c.digest == digest, sessions.c.expires > time.time())).mappings().first()
                if session:
                    return session
        raise HTTPException(401, "请重新登录")

    def otp_digest(email, code):
        return hmac.new(secret, f"{email}|{code}".encode(), "sha256").hexdigest()

    @app.post(prefix + "/auth/code")
    def request_code(body: Address):
        now = int(time.time())
        code = f"{secrets.randbelow(1000000):06}"
        values = dict(email=body.email, created=now, digest=otp_digest(body.email, code), tries=0)
        with engine.begin() as conn:
            conn.execute(codes.delete().where(codes.c.email == body.email, codes.c.created <= now - 60))
            if not insert_once(conn, codes, values):
                raise HTTPException(429, "请稍后再获取验证码")
        try:
            deliver(body.email, code)
        except (KeyError, OSError, smtplib.SMTPException):
            with engine.begin() as conn:
                conn.execute(codes.delete().where(codes.c.digest == values["digest"]))
            raise HTTPException(503, "验证码暂时无法发送")
        return {"expires_in": 300}

    @app.post(prefix + "/auth/login")
    def login(body: Login):
        now = int(time.time())
        with engine.begin() as conn:
            attempt = conn.execute(codes.update().where(
                codes.c.email == body.email, codes.c.created > now - 300, codes.c.tries < 5
            ).values(tries=codes.c.tries + 1).returning(codes.c.digest)).scalar()
            if attempt and hmac.compare_digest(attempt, otp_digest(body.email, body.code)):
                conn.execute(codes.delete().where(codes.c.email == body.email))
                insert_once(conn, users, {"email": body.email})
                token = secrets.token_urlsafe(32)
                installation = str(body.installation)
                expired = sa.select(sessions.c.digest).where(sa.or_(
                    sessions.c.installation == installation, sessions.c.expires <= now))
                conn.execute(devices.delete().where(devices.c.session.in_(expired)))
                conn.execute(sessions.delete().where(sa.or_(sessions.c.installation == installation,
                                                           sessions.c.expires <= now)))
                conn.execute(sessions.insert().values(email=body.email, installation=installation,
                             digest=hashlib.sha256(token.encode()).hexdigest(), expires=now + 30 * 86400))
                return {"token": token, "email": body.email}
        raise HTTPException(401, "验证码错误或已过期")

    @app.delete(prefix + "/auth/session")
    def logout(session=Depends(authenticate)):
        with engine.begin() as conn:
            conn.execute(devices.delete().where(devices.c.session == session["digest"]))
            conn.execute(sessions.delete().where(sessions.c.digest == session["digest"]))
        return {"ok": True}

    @app.get(prefix + "/me/preferences")
    def preferences(session=Depends(authenticate)):
        with engine.connect() as conn:
            return dict(conn.execute(sa.select(users).where(
                users.c.email == session["email"])).mappings().one())

    @app.put(prefix + "/me/preferences")
    def save_preferences(body: Preferences, session=Depends(authenticate)):
        with engine.begin() as conn:
            conn.execute(users.update().where(users.c.email == session["email"]).values(**body.model_dump()))
            day = datetime.now(BEIJING).date().isoformat()
            conn.execute(digests.delete().where(digests.c.email == session["email"], digests.c.day == day))
        return body.model_dump()

    @app.get(prefix + "/me/transactions")
    def transactions(session=Depends(authenticate)):
        return ledger.history(engine, session["email"])

    @app.put(prefix + "/me/transactions/{event_id}")
    def record_transaction(event_id: UUID, body: ledger.Entry, session=Depends(authenticate)):
        return ledger.record(engine, session["email"], str(event_id), body)

    @app.put(prefix + "/me/transactions/{event_id}/opening")
    def edit_opening(event_id: UUID, body: ledger.OpeningEdit, session=Depends(authenticate)):
        return ledger.edit_opening(engine, session["email"], str(event_id), body)

    @app.delete(prefix + "/me/transactions/{event_id}")
    def undo_transaction(event_id: UUID, session=Depends(authenticate)):
        return ledger.undo(engine, session["email"], str(event_id))

    @app.get(prefix + "/me/holdings")
    def my_holdings(session=Depends(authenticate)):
        return dict(holdings.overview(engine, session["email"], include_earnings=True),
                    transactions_enabled=True, opening_edit_enabled=True)

    @app.put(prefix + "/me/holdings/{lot_id}")
    def save_lot(lot_id: UUID, body: holdings.Lot, session=Depends(authenticate)):
        return holdings.save(engine, session["email"], body, str(lot_id))

    @app.delete(prefix + "/me/holdings/{lot_id}")
    def delete_lot(lot_id: UUID, version: int = Query(ge=1, le=2147483647), session=Depends(authenticate)):
        return holdings.remove(engine, session["email"], str(lot_id), version)

    @app.delete(prefix + "/me/holdings/by-code/{code}")
    def delete_position(code: str, revision: str = Query(pattern="^[0-9a-f]{64}$"), session=Depends(authenticate)):
        return holdings.remove_position(engine, session["email"], code, revision)

    @app.put(prefix + "/me/risk-plan")
    def save_plan(body: holdings.Plan, session=Depends(authenticate)):
        return holdings.save(engine, session["email"], body)

    @app.post(prefix + "/me/holdings/{code}/refresh")
    def refresh_position(code: str, session=Depends(authenticate)):
        reviews.refresh(engine, session["email"], code)
        return {"ok": True}

    @app.post(prefix + "/me/reviews/{code}")
    def review_position(code: str, session=Depends(authenticate)):
        return reviews.create(engine, session["email"], code)

    @app.get(prefix + "/me/reviews")
    def review_history(session=Depends(authenticate)):
        return reviews.history(engine, session["email"])

    @app.get(prefix + "/me/reviews/{review_id}")
    def review_detail(review_id: UUID, session=Depends(authenticate)):
        return reviews.past(engine, session["email"], str(review_id))

    @app.delete(prefix + "/me/reviews/{review_id}")
    def delete_review(review_id: UUID, session=Depends(authenticate)):
        return reviews.past(engine, session["email"], str(review_id), remove=True)

    @app.get(prefix + "/funds")
    def fund_search(q: str = Query("", max_length=64), watch: bool = False, session=Depends(authenticate)):
        return funds.search(engine, session["email"], q, watch)

    @app.get(prefix + "/funds/{code}")
    def fund_detail(code: str, session=Depends(authenticate)):
        return funds.detail(engine, code, session["email"])

    @app.get(prefix + "/funds/{code}/analysis")
    def fund_analysis(code: str, session=Depends(authenticate)):
        return market.analyze(engine, code)

    @app.get(prefix + "/funds/{code}/portfolio")
    def fund_portfolio(code: str, session=Depends(authenticate)):
        return market.portfolio(engine, code)

    @app.get(prefix + "/funds/{code}/backtest")
    def fund_backtest(code: str, session=Depends(authenticate)):
        return backtest.report(engine, code)

    @app.post(prefix + "/funds/{code}/trade-check")
    def check_trade(code: str, body: trade.TradeInput, session=Depends(authenticate)):
        return trade.check(engine, code, body)

    @app.put(prefix + "/funds/{code}/watch")
    def watch_fund(code: str, enabled: bool, session=Depends(authenticate)):
        return funds.set_watch(engine, session["email"], code, enabled)

    @app.get(prefix + "/reports")
    def feed(watch: bool = False, cursor: str = "", limit: int = Query(30, ge=1, le=100), category: str = "",
             session=Depends(authenticate)):
        user = preferences(session) if watch else None
        query = today_query(datetime.now(BEIJING))
        if category:
            if category not in CATEGORIES:
                raise HTTPException(400, "未知资讯分类")
            query = query.where(report_meta.c.category == category)
        if cursor:
            try:
                stamp, key = cursor.split(".", 1)
                published = int(stamp)
                if not 0 < published < 10**11 or len(key) != 64:
                    raise ValueError()
            except ValueError:
                raise HTTPException(400, "分页参数错误")
            query = query.where(sa.or_(reports.c.published < published,
                                sa.and_(reports.c.published == published, reports.c.id < key)))
        items = []
        with engine.connect() as conn:
            for row in conn.execute(query.order_by(reports.c.published.desc(), reports.c.id.desc())).mappings():
                if user and (not (user["stocks"] or user["industries"]) or not matches(row, user)):
                    continue
                if len(items) == limit:
                    last = items[-1]
                    return {"items": items, "cursor": f"{last['published']}.{last['id']}"}
                items.append({k: v for k, v in row.items() if k not in ("content", "event_id", "reasons")})
        return {"items": items, "cursor": ""}

    @app.get(prefix + "/reports/{report_id}")
    def detail(report_id: str, session=Depends(authenticate)):
        with engine.connect() as conn:
            row = conn.execute(indexed_reports().add_columns(report_meta.c.original)
                               .where(reports.c.id == report_id)).mappings().first()
            if not row:
                raise HTTPException(404, "资讯已下线")
            related = []
            if row["event_id"]:
                query = sa.select(reports.c.id, reports.c.source, reports.c.url, reports.c.title).join(
                    report_meta, reports.c.id == report_meta.c.report_id
                ).where(report_meta.c.event_id == row["event_id"], reports.c.id != report_id)
                related = [dict(r) for r in conn.execute(query).mappings()]
            result = {**row, "related": related}
            doc = document_for(conn, report_id)
            if doc:
                result["document"] = describe(conn, doc)
                if doc["pages"]:
                    result["content"] = "\f".join(doc["pages"])
            return result

    @app.post(prefix + "/reports/{report_id}/document")
    def prioritize(report_id: str, session=Depends(authenticate)):
        now = int(time.time())
        with engine.begin() as conn:
            doc = document_for(conn, report_id)
            if not doc:
                raise HTTPException(404, "这条资讯没有公告附件")
            values = {"priority": 101}
            if doc["status"] in ("failed", "partial") and doc["next_try"] <= now:
                values.update(status="queued", attempts=0, message="", next_try=0)
            conn.execute(documents.update().where(documents.c.id == doc["id"],
                         documents.c.status == doc["status"], documents.c.status != "ready").values(**values))
            return describe(conn, document_for(conn, report_id))

    @app.get(prefix + "/sources")
    def sources(session=Depends(authenticate)):
        with engine.connect() as conn:
            states = {s["source"]: s for s in conn.execute(sa.select(source_state)).mappings()}
            recent = sa.select(source_runs.c.source, sa.func.count().label("runs"),
                sa.func.sum(sa.case((source_runs.c.coverage == "gap", 1), else_=0)).label("gaps"),
                sa.func.sum(sa.case((source_runs.c.coverage == "error", 1), else_=0)).label("errors"),
                sa.func.sum(source_runs.c.received).label("received"),
                sa.func.sum(source_runs.c.inserted).label("inserted"),
                sa.func.sum(source_runs.c.invalid).label("invalid")
            ).where(source_runs.c.started >= int(time.time()) - 86400).group_by(source_runs.c.source)
            totals = {s["source"]: dict(s) for s in conn.execute(recent).mappings()}
            newest = dict(conn.execute(sa.select(reports.c.source, sa.func.max(reports.c.published))
                                       .group_by(reports.c.source)).all())
            return {"items": [{"source": key, "name": name, **states.get(key, {}),
                               "latest_published": newest.get(name, 0), "last_24h": totals.get(key, {})}
                                for key, name in (SOURCES | DOCUMENT_SOURCES | funds.FUND_SOURCES | market.SOURCES).items()]}

    @app.put(prefix + "/me/device")
    def register(body: Device, session=Depends(authenticate)):
        key = session["digest"]
        with engine.begin() as conn:
            if not insert_once(conn, devices, {"session": key, "token": body.token}):
                conn.execute(devices.update().where(devices.c.session == key,
                    devices.c.token != body.token).values(token=body.token, retry_after=0))
        return {"ok": True}

    @app.get(prefix + "/me/digest")
    def pending(session=Depends(authenticate)):
        day = datetime.now(BEIJING).date().isoformat()
        with engine.connect() as conn:
            seen = sa.select(receipts).where(receipts.c.email == session["email"],
                   receipts.c.day == day, receipts.c.installation == session["installation"]).exists()
            row = conn.execute(sa.select(digests).join(users).where(
                digests.c.email == session["email"], digests.c.day == day, users.c.enabled,
                ~seen)).mappings().first()
            return dict(row) if row else {}

    @app.put(prefix + "/me/digest/{day}")
    def acknowledge(day: str, session=Depends(authenticate)):
        with engine.begin() as conn:
            if not conn.scalar(sa.select(digests.c.day).where(
                    digests.c.email == session["email"], digests.c.day == day)):
                raise HTTPException(404, "提醒不存在")
            insert_once(conn, receipts, dict(email=session["email"], day=day,
                                            installation=session["installation"]))
        return {"ok": True}

    return app
