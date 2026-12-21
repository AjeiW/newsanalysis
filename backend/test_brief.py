import tempfile
import unittest
from unittest.mock import patch
from datetime import datetime
from pathlib import Path
from uuid import uuid4

import sqlalchemy as sa
from fastapi.testclient import TestClient

from .collector import BEIJING, backfill, collect, ingest, make_digests, parse_item, today_query
from .database import documents, engine_for, fund_details, fund_navs, funds, report_meta, reports, source_state
from .documents import process_next
from .main import create_app
from .push import notify


class BriefTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.db = engine_for("sqlite:///" + (Path(temp.name) / "test.db").as_posix())
        self.addCleanup(self.db.dispose)
        self.codes = {}
        self.client = TestClient(create_app(self.db, self.codes.__setitem__, jobs=False))
        self.now = datetime.now(BEIJING)
        self.stamp = int(self.now.timestamp())
        self.item = {"id": 1, "title": "公司年报", "ctime": self.stamp,
                     "stock": [{"code": "000001"}, {"stockCode": "600123", "name": "样本股份"}]}

    def login(self, email):
        response = self.client.post("/api/v1/auth/code", json={"email": email})
        self.assertEqual(response.status_code, 200)
        body = dict(email=email, code=self.codes[email], installation=str(uuid4()))
        result = self.client.post("/api/v1/auth/login", json=body)
        self.assertEqual(result.status_code, 200)
        self.assertEqual(self.client.post("/api/v1/auth/login", json=body).status_code, 401)
        return {"Authorization": "Bearer " + result.json()["token"]}

    def test_cached_hugangshen_fund_can_be_opened_and_recorded(self):
        with self.db.begin() as conn:
            conn.execute(source_state.insert().values(source="fund_catalog", last_ok=self.stamp,
                                                      next_try=self.stamp + 86400))
            conn.execute(funds.insert(), [
                dict(code="026448", name="大摩沪港深科技混合A", kind="混合型-偏股", market="", initials="DMHGSKJHHA"),
                dict(code="026449", name="大摩沪港深科技混合C", kind="混合型-偏股", market="", initials="DMHGSKJHHC"),
                dict(code="000003", name="沪港深混合(QDII)", kind="混合型", market="", initials="HGS")])
            for code in ("026448", "026449"):
                conn.execute(fund_details.insert().values(code=code, profile={"manager": "示例"},
                                                          next_try=self.stamp + 300))
        self.client = TestClient(create_app(self.db, self.codes.__setitem__, jobs=False))
        headers = self.login("a@example.org")
        path = "/api/v1/funds"
        for code in ("026448", "026449"):
            result = self.client.get(path, params={"q": code}, headers=headers).json()
            self.assertEqual(result["updated"], self.stamp)
            self.assertEqual(result["items"][0]["market"], "场外基金")
            self.assertEqual(self.client.get(path + "/" + code, headers=headers).json()["code"], code)
            lot = dict(code=code, version=0, shares="100", cost="100", bought="2026-05-11",
                       confirmed="2026-05-12", channel="ttfund")
            response = self.client.put("/api/v1/me/holdings/" + str(uuid4()), headers=headers, json=lot)
            self.assertEqual(response.status_code, 200)
        self.assertEqual(self.client.get(path + "/000003", headers=headers).status_code, 422)

    def test_fund_search_watch_and_detail(self):
        path = "/api/v1/funds"
        self.assertEqual(self.client.get(path).status_code, 401)
        a = self.login("a@example.org")
        b = self.login("b@example.org")
        with self.db.begin() as conn:
            conn.execute(source_state.insert().values(source="fund_catalog", last_ok=self.stamp,
                                                      next_try=self.stamp + 86400))
            conn.execute(funds.insert(), [
                dict(code="000001", name="样本混合A", kind="混合型", market="场外基金", initials="YBHHA"),
                dict(code="000002", name="样本货币", kind="货币型", market="", initials="YBHB")])
            conn.execute(fund_details.insert().values(code="000001", profile={"manager":"示例"},
                                                       next_try=self.stamp + 300))
            conn.execute(fund_navs.insert().values(code="000001", day="2025-10-20", unit="1.01",
                                                    source="trend", fetched=self.stamp))
        for q in ("样本混合", "ybHH", "000001"):
            rows = self.client.get(path, params={"q":q}, headers=a).json()["items"]
            self.assertEqual([r["code"] for r in rows], ["000001"])
        self.assertEqual(self.client.get(path + "/000002", headers=a).status_code, 422)
        self.assertEqual(self.client.get(path + "/123", headers=a).status_code, 400)
        for suffix in ("/analysis", "/portfolio", "/backtest"):
            self.assertEqual(self.client.get(path + "/000001" + suffix).status_code, 401)
            self.assertEqual(self.client.get(path + "/123" + suffix, headers=a).status_code, 400)
            self.assertEqual(self.client.get(path + "/000002" + suffix, headers=a).status_code, 422)
        check = path + "/000001/trade-check"
        body = {"side": "buy", "channel": "ttfund", "amount": "100.00"}
        self.assertEqual(self.client.post(check, json=body).status_code, 401)
        for bad in (dict(amount="-1"), dict(amount="0.001"), dict(price="1.0001"), dict(side="transfer")):
            self.assertEqual(self.client.post(check, json=body | bad, headers=a).status_code, 422)
        with patch("backend.funds.trade_snapshot", return_value=None):
            result = self.client.post(check, json=body, headers=a).json()
            self.assertEqual(result["status"], "unknown")
            self.assertNotIn("申购费试算", result["facts"])
        target = path + "/000001/watch?enabled="
        for _ in range(2):
            self.assertTrue(self.client.put(target + "true", headers=a).json()["watched"])
        self.assertEqual(self.client.get(path + "?watch=true", headers=b).json()["items"], [])
        detail = self.client.get(path + "/000001", headers=a).json()
        self.assertTrue(detail["watched"])
        self.assertEqual(detail["navs"][0]["unit"], "1.01")
        self.assertFalse(self.client.put(target + "false", headers=a).json()["watched"])
        self.assertEqual(self.client.get(path + "?watch=true", headers=a).json()["items"], [])

    def test_invalid_record_and_duplicates(self):
        rows = [self.item, dict(self.item, ctime="bad"), dict(self.item, id=2), self.item]
        self.assertEqual(ingest(self.db, rows, self.stamp), (2, 1))
        self.assertEqual(ingest(self.db, rows, self.stamp), (0, 1))
        with self.db.connect() as conn:
            self.assertEqual(conn.scalar(sa.select(sa.func.count()).select_from(reports)), 2)

    def announcement(self, title, code="600123"):
        return dict(art_code="AN202612181234567890", title=title,
                    codes=[dict(stock_code=code, short_name="样本股份")],
                    display_time=self.now.strftime("%Y-%m-%d %H:%M:%S:123"))

    def test_categories_cleaning_and_priority(self):
        examples = {
            "公司年度报告": "financials", "预计净利润增长50%": "forecast",
            "样本股份拟实施重大资产重组": "business", "光模块进入大规模放量阶段": "industry",
            "央行降息25个基点": "macro", "创业板指跌幅扩大至1%": "market",
            "新药临床试验申请获批准": "business", "纽约期金回落": "market",
            "样本企业据悉将收购半导体业务": "business",
        }
        for title, category in examples.items():
            with self.subTest(title=title):
                result = parse_item(dict(self.item, title=title), self.stamp)
                self.assertEqual(result["category"], category)
        for title in ("美军打击贩毒船", "涨停股票扫码领取", "关于股份回购的法律意见书", "湖南发布暴雪预警"):
            self.assertIsNone(parse_item(dict(self.item, title=title, tag="A股"), self.stamp))
        raw = "<b>营收</b>&nbsp;增长30%<script>x()</script>"
        row = parse_item(dict(self.item, digest=raw, field=[{"name": "电池"}],
                              url="javascript:alert(1)", ctime=self.stamp * 1000), self.stamp)
        self.assertEqual(row["original"]["content"], raw)
        self.assertEqual((row["content"], row["industry"], row["url"]), ("营收 增长30%", "电池", ""))
        self.assertGreaterEqual(row["importance"], 70)
        self.assertIn("量化数据", row["reasons"])

    def test_cross_source_event_and_links(self):
        auth = self.login("events@example.org")
        stock = [{"name": "样本股份", "code": "600123"}]
        title = "样本股份：公告称拟回购公司股份金额为2亿元"
        first = dict(self.item, title=title, stock=stock)
        second = self.announcement("样本股份:关于拟回购公司股份金额为2亿元的公告")
        ingest(self.db, [first], self.stamp)
        self.assertEqual(ingest(self.db, [second, second, {}], self.stamp, "eastmoney"), (1, 1))
        path = "/api/v1/reports"
        page = self.client.get(path + "?category=company", headers=auth).json()
        self.assertEqual(len(page["items"]), 1)
        self.assertNotIn("original", page["items"][0])
        detail = self.client.get(path + "/" + page["items"][0]["id"], headers=auth).json()
        self.assertEqual(len(detail["related"]), 1)
        self.assertIn("600123/AN202612181234567890.html", detail["related"][0]["url"])
        settings = dict(stocks=["600123"], industries=[], enabled=True, remind_at="00:00")
        self.client.put("/api/v1/me/preferences", json=settings, headers=auth).raise_for_status()
        make_digests(self.db, self.now)
        digest = self.client.get("/api/v1/me/digest", headers=auth).json()
        self.assertEqual(digest["count"], 1)
        changes = [dict(first, id=2, title=title.replace("2亿", "3亿")),
                   dict(first, id=3, title=title + "（修正）"),
                   dict(first, id=4, stock=[{"code": "000001", "name": "另一家公司"}]),
                   dict(first, id=5, title="央行降准")]
        ingest(self.db, changes, self.stamp)
        result = self.client.get(path + "?category=company&watch=true", headers=auth).json()
        self.assertEqual(len(result["items"]), 3)
        self.assertEqual(len(self.client.get(path, headers=auth).json()["items"]), 5)
        self.assertEqual(self.client.get(path + "?category=unknown", headers=auth).status_code, 400)

    def test_old_database_backfill_is_repeatable(self):
        row = parse_item(self.item, self.stamp)
        old = {key: row[key] for key in reports.c.keys()}
        with self.db.begin() as conn:
            conn.execute(reports.insert(), [old, dict(old, id="b" * 64, title="湖南暴雪预警", content="降温")])
        backfill(self.db)
        backfill(self.db)
        with self.db.connect() as conn:
            self.assertEqual(conn.scalar(sa.select(sa.func.count()).select_from(report_meta)), 2)
            self.assertEqual(conn.execute(today_query(self.now)).mappings().one()["id"], old["id"])

    def test_similar_titles_must_agree_on_status_date_and_amount(self):
        title = "样本股份计划投资建设年产10万吨高性能电池材料生产项目，拟投资20亿元"
        first = dict(self.item, title=title, stock=[{"code": "600123", "name": "样本股份"}])
        more = [dict(first, id=2, title=title.replace("建设", "新建")),
                dict(first, id=3, title=title.replace("20亿", "21亿")),
                dict(first, id=4, title=title + "终止"),
                dict(first, id=5, ctime=self.stamp - 86400)]
        ingest(self.db, [first, *more], self.stamp)
        with self.db.connect() as conn:
            events = conn.execute(sa.select(report_meta.c.event_id)).scalars().all()
            self.assertEqual(len(set(events)), 4)
            self.assertEqual(len(conn.execute(today_query(self.now)).all()), 3)

    @patch("backend.collector.fetch_page")
    def test_partial_source_failure_and_filtered_first_page(self, fetch):
        def sample(client, source, page):
            if source == "10jqka":
                raise ValueError("unavailable")
            if source != "eastmoney":
                return []
            return {1: [self.announcement("关于董事辞职的公告")],
                    2: [self.announcement("样本股份:重大合同公告")]}.get(page, [])
        fetch.side_effect = sample
        with self.assertLogs("brief", level="WARNING"):
            self.assertEqual(collect(self.db), 1)
            self.assertEqual(collect(self.db), 0)
        self.assertEqual(sum(call.args[1] == "10jqka" for call in fetch.call_args_list), 1)
        self.assertEqual([call.args[2] for call in fetch.call_args_list if call.args[1] == "eastmoney"],
                         [1, 2, 3, 1, 2])
        auth = self.login("status@example.org")
        self.assertEqual(self.client.get("/api/v1/sources").status_code, 401)
        states = self.client.get("/api/v1/sources", headers=auth).json()["items"]
        self.assertEqual(next(s for s in states if s["source"] == "10jqka")["failures"], 1)

    def test_document_auth_priority_and_full_text(self):
        auth = self.login("document@example.org")
        ingest(self.db, [self.announcement("样本股份:重大合同公告")], self.stamp, "eastmoney")
        page = self.client.get("/api/v1/reports", headers=auth).json()["items"][0]
        path = "/api/v1/reports/" + page["id"]
        self.assertNotIn("content", page)
        self.assertEqual(self.client.post(path + "/document").status_code, 401)
        self.assertEqual(self.client.post(path + "/document", headers=auth).json()["status"], "queued")
        with self.db.begin() as conn:
            self.assertEqual(conn.scalar(sa.select(documents.c.priority)), 101)
            conn.execute(documents.update().values(status="ready", kind="pdf",
                         pages=["第一页", "第二页" * 4000, "末页"], ocr_pages=[3]))
        detail = self.client.get(path, headers=auth).json()
        self.assertEqual(detail["content"].split("\f"), ["第一页", "第二页" * 4000, "末页"])
        self.assertEqual(detail["document"]["ocr_pages"], [3])
        self.assertEqual(detail["document"]["page_count"], 3)
        self.assertEqual(detail["original"]["title"], "样本股份:重大合同公告")
        self.assertEqual(self.client.post(path + "/document", headers=auth).json()["status"], "ready")

    def test_document_pause_survives_restart_and_is_visible_without_charging_attempts(self):
        auth = self.login("breaker@example.org")
        ingest(self.db, [self.announcement("样本股份:重大合同公告")], self.stamp, "eastmoney")
        until = self.stamp + 600
        with self.db.begin() as conn:
            conn.execute(source_state.insert().values(source="publisher", failures=3,
                         next_try=until, message="来源连接失败，已暂停该来源"))
            path = "/api/v1/reports/" + conn.scalar(sa.select(reports.c.id))
        restarted = engine_for(self.db.url)
        self.addCleanup(restarted.dispose)
        client = TestClient(create_app(restarted, self.codes.__setitem__, jobs=False))
        sources = client.get("/api/v1/sources", headers=auth).json()["items"]
        state = next(s for s in sources if s["source"] == "publisher")
        self.assertEqual((state["failures"], state["next_try"]), (3, until))
        self.assertIn("暂停", state["message"])
        detail = client.get(path, headers=auth).json()["document"]
        self.assertEqual((detail["status"], detail["next_try"]), ("retry", until))
        self.assertEqual(client.post(path + "/document", headers=auth).json(), detail)
        self.assertFalse(process_next(restarted, None))
        with restarted.begin() as conn:
            self.assertEqual(conn.scalar(sa.select(documents.c.attempts)), 0)
            conn.execute(documents.update().values(pdf_url="https://static.cninfo.com.cn/finalpage/2026-12-18/1234567890.PDF"))
        self.assertEqual(client.get(path, headers=auth).json()["document"]["status"], "queued")

    def test_auth_and_feed(self):
        path = "/api/v1/reports"
        self.assertEqual(self.client.get(path).status_code, 401)
        auth = self.login("reader@example.org")
        ingest(self.db, [self.item, dict(self.item, id=2)], self.stamp)
        page = self.client.get(path, params={"limit": 1}, headers=auth).json()
        next_page = self.client.get(path, params={"cursor": page["cursor"]}, headers=auth).json()
        key = page["items"][0]["id"]
        self.assertNotEqual(key, next_page["items"][0]["id"])
        self.assertEqual(self.client.get(path + "/" + key, headers=auth).json()["content"], "公司年报")
        self.client.delete("/api/v1/auth/session", headers=auth)
        self.assertEqual(self.client.get(path, headers=auth).status_code, 401)

    def test_watch_and_notification_isolation(self):
        a, b = self.login("a@example.org"), self.login("b@example.org")
        settings = dict(stocks=["600123"], industries=[], enabled=True, remind_at="00:00")
        response = self.client.put("/api/v1/me/preferences", json=settings, headers=a)
        self.assertEqual(response.status_code, 200)
        ingest(self.db, [self.item, dict(self.item, id=2, stock=[])], self.stamp)
        for auth, count in ((a, 1), (b, 0)):
            page = self.client.get("/api/v1/reports?watch=true", headers=auth).json()
            self.assertEqual(len(page["items"]), count)
        path = "/api/v1/me/digest"
        token = "mock-device-token-for-brief"
        self.client.put("/api/v1/me/device", json={"token": token}, headers=a).raise_for_status()
        make_digests(self.db, self.now)
        make_digests(self.db, self.now)
        sent = []

        def send(value):
            sent.append(value)
            return "accepted"

        notify(self.db, send)
        notify(self.db, send)
        self.assertEqual(sent, [token])
        self.assertEqual(self.client.get(path, headers=b).json(), {})
        digest = self.client.get(path, headers=a).json()
        self.assertEqual(digest["count"], 1)
        for _ in range(2):
            self.assertEqual(self.client.put(path + "/" + digest["day"], headers=a).status_code, 200)
        self.assertEqual(self.client.get(path, headers=a).json(), {})
