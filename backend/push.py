"""FCM 只发送同步信号，资讯由设备凭当前登录会话领取。"""
import logging
import time
from datetime import datetime
from functools import cache

import sqlalchemy as sa

from .collector import BEIJING
from .database import devices, digests, receipts, sessions, users


@cache
def firebase():
    import firebase_admin
    return firebase_admin.initialize_app(options={"httpTimeout": 10})


def send(token):
    from firebase_admin import messaging
    message = messaging.Message(token=token, data={"kind": "digest"},
                                android=messaging.AndroidConfig(priority="high"))
    try:
        return messaging.send(message, app=firebase())
    except messaging.UnregisteredError:
        return None


def notify(engine, deliver=send):
    now = int(time.time())
    day = datetime.now(BEIJING).date().isoformat()
    seen = sa.select(receipts).where(receipts.c.email == sessions.c.email,
            receipts.c.installation == sessions.c.installation, receipts.c.day == day).exists()
    pending = sa.and_(devices.c.sent_day.is_distinct_from(day), devices.c.retry_after <= now)
    query = (sa.select(devices).join(sessions, sessions.c.digest == devices.c.session)
             .join(users, users.c.email == sessions.c.email)
             .join(digests, digests.c.email == users.c.email)
             .where(pending, sessions.c.expires > now, users.c.enabled, digests.c.day == day, ~seen))
    with engine.connect() as conn:
        rows = conn.execute(query).mappings().all()
    for row in rows:
        device = sa.and_(devices.c.session == row["session"], devices.c.token == row["token"])
        with engine.begin() as conn:
            claim = conn.execute(devices.update().where(device, pending).values(retry_after=now + 600))
            if not claim.rowcount:
                continue
        try:
            message_id = deliver(row["token"])
        except Exception as error:
            logging.getLogger("uvicorn.error").warning("FCM 提交失败 %s", type(error).__name__)
            continue
        with engine.begin() as conn:
            if message_id:
                conn.execute(devices.update().where(device).values(sent_day=day, retry_after=0))
            else:
                conn.execute(devices.delete().where(device))
