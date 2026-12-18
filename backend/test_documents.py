import json
import time
import unittest
from datetime import datetime
from unittest.mock import patch

import httpx
import sqlalchemy as sa

from .collector import collect, ingest, matches, parse_item
from .database import documents, document_refs, engine_for, report_meta, reports, source_runs, source_state
from .documents import MAX_BYTES, Unreadable, download, extract_pdf, process_next, publisher_text, record_result
from .sources import BEIJING, CN_ROOT, fetch_page


def example_pdf():
    # A genuine two-page PDF with no third-party samples or runtime font dependency.
    objects = [
        b"<< /Type /Catalog /Pages 2 0 R >>",
        b"<< /Type /Pages /Kids [3 0 R 4 0 R] /Count 2 >>",
    ]
    for number in (6, 7):
        objects.append(b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] "
                       b"/Resources << /Font << /F1 5 0 R >> >> /Contents %d 0 R >>" % number)
    objects.append(b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>")
    for label in [b"Revenue 1,234.50", b"Profit -722.11 12.4%"]:
        data = b"BT /F1 14 Tf 50 700 Td (" + label + b") Tj ET"
        objects.append(b"<< /Length %d >>\nstream\n" % len(data) + data + b"\nendstream")
    raw = b"%PDF-1.4\n"
    offsets = []
    for i, obj in enumerate(objects, 1):
        offsets.append(len(raw))
        raw += b"%d 0 obj\n" % i + obj + b"\nendobj\n"
    xref = len(raw)
    raw += b"xref\n0 8\n0000000000 65535 f \n"
    for offset in offsets:
        raw += b"%010d 00000 n \n" % offset
    return raw + b"trailer\n<< /Size 8 /Root 1 0 R >>\nstartxref\n%d\n%%%%EOF\n" % xref


class DocumentTest(unittest.TestCase):
    def setUp(self):
        self.db = engine_for("sqlite://")
        self.addCleanup(self.db.dispose)
        self.now = int(time.time())
        stamp = datetime.fromtimestamp(self.now, BEIJING)
        day = stamp.date().isoformat()
        self.cn = dict(secCode="600123", secName="样本股份", announcementId="1234567890",
                       announcementTitle="关于重大资产重组的公告", announcementTime=self.now * 1000,
                       adjunctUrl=f"finalpage/{day}/1234567890.PDF")
        self.em = dict(art_code="AN20261218123456789", title="样本股份:关于重大资产重组的公告",
                       codes=[dict(stock_code="600123", short_name="样本股份")],
                       display_time=stamp.strftime("%Y-%m-%d %H:%M:%S:000"), notice_date=day)

    def job(self):
        with self.db.connect() as conn:
            return conn.execute(sa.select(documents)).mappings().one()

    def test_real_pdf_cached_across_sources_and_restarts(self):
        requests = []

        def handler(request):
            requests.append(str(request.url))
            return httpx.Response(200, content=example_pdf())

        for _ in range(2):
            ingest(self.db, [self.em], self.now, "eastmoney")
            ingest(self.db, [self.cn], self.now, "cninfo_sz")
        with self.db.connect() as conn:
            self.assertEqual(conn.scalar(sa.select(sa.func.count()).select_from(document_refs)), 2)
        with httpx.Client(transport=httpx.MockTransport(handler)) as client:
            self.assertTrue(process_next(self.db, client))
            self.assertFalse(process_next(self.db, client))
        self.assertEqual(requests, [CN_ROOT + self.cn["adjunctUrl"]])
        job = self.job()
        self.assertEqual(job["status"], "ready")
        self.assertEqual(job["pages"], ["Revenue 1,234.50", "Profit -722.11 12.4%"])
        self.assertEqual(len(job["checksum"]), 64)

    def test_revised_titles_do_not_share_files(self):
        ingest(self.db, [self.cn], self.now, "cninfo_sh")
        ingest(self.db, [dict(self.em, title=self.em["title"] + "（更正）")], self.now, "eastmoney")
        with self.db.connect() as conn:
            self.assertEqual(conn.scalar(sa.select(sa.func.count()).select_from(documents)), 2)

    def test_public_evening_filing_keeps_its_next_day_disclosure_date(self):
        tomorrow = datetime.fromtimestamp(self.now + 86400, BEIJING).date().isoformat()
        evening = dict(self.cn, storageTime=self.now * 1000,
                       announcementTime=(self.now + 86400) * 1000,
                       adjunctUrl=f"finalpage/{tomorrow}/1234567890.PDF")
        parsed = parse_item(evening, self.now, "cninfo_sz")
        self.assertEqual(parsed["published"], self.now)
        self.assertEqual(parsed["original"]["notice_day"], tomorrow)
        self.assertIsNone(parse_item(dict(evening, storageTime=(self.now + 10) * 1000),
                                     self.now, "cninfo_sz"))
        ingest(self.db, [evening], self.now, "cninfo_sz")
        ingest(self.db, [dict(self.em, notice_date=tomorrow)], self.now, "eastmoney")
        self.assertEqual(self.job()["em_code"], self.em["art_code"])

    def test_stock_and_bond_share_only_the_same_issuer_filing(self):
        ingest(self.db, [self.cn], self.now, "cninfo_sh")
        earlier = datetime.fromtimestamp(self.now - 86400, BEIJING).strftime("%Y-%m-%d %H:%M:%S")
        bond = dict(stock_code="118056", short_name="样本转债")
        em = dict(self.em, codes=[bond, *self.em["codes"]], display_time=earlier)
        ingest(self.db, [em], self.now, "eastmoney")
        self.assertTrue(self.job()["pdf_url"])
        self.assertEqual(self.job()["em_code"], em["art_code"])
        with self.db.connect() as conn:
            events = conn.scalars(sa.select(report_meta.c.event_id)).all()
            self.assertEqual(len(set(events)), 1)
            row = conn.execute(sa.select(reports).where(reports.c.id == events[0])).mappings().one()
            self.assertTrue(matches(row, {"stocks": ["118056"], "industries": []}))

    def test_document_host_throttle_does_not_block_publisher(self):
        ingest(self.db, [self.cn], self.now, "cninfo_sh")
        ingest(self.db, [dict(self.em, title="样本股份:回购公告")], self.now, "eastmoney")
        calls = []

        def handler(request):
            calls.append(request.url.host)
            if request.url.host == "static.cninfo.com.cn":
                return httpx.Response(429, headers={"Retry-After": "2400"})
            return httpx.Response(200, json={"data": {"art_code": self.em["art_code"],
                                 "page_size": 1, "notice_content": "回购正文"}})
        with httpx.Client(transport=httpx.MockTransport(handler)) as client:
            with self.assertLogs("brief", level="WARNING"):
                self.assertTrue(process_next(self.db, client))
            self.assertTrue(process_next(self.db, client))
            with self.db.begin() as conn:
                conn.execute(documents.update().values(next_try=0))
            self.assertFalse(process_next(self.db, client))
        self.assertEqual(calls, ["static.cninfo.com.cn", "np-cnotice-stock.eastmoney.com"])

    def test_disconnects_pause_only_publisher_then_probe_and_recover(self):
        items = [dict(self.em, art_code=f"AN20261218123456{i:03}", title=f"样本股份:第{i}次回购公告")
                 for i in range(7)]
        ingest(self.db, items, self.now, "eastmoney")
        calls = []

        def handler(request):
            if request.url.host == "static.cninfo.com.cn":
                return httpx.Response(200, content=example_pdf())
            calls.append(request.url.params["art_code"])
            if len(calls) == 2:
                raise httpx.ReadTimeout("slow")
            if len(calls) <= 4:
                raise httpx.RemoteProtocolError("disconnected")
            return httpx.Response(200, json={"data": {"art_code": calls[-1],
                                  "page_size": 1, "notice_content": "回购正文"}})

        def state():
            with self.db.connect() as conn:
                return conn.execute(sa.select(source_state).where(
                    source_state.c.source == "publisher")).mappings().one()

        with httpx.Client(transport=httpx.MockTransport(handler)) as client, \
                patch("backend.documents.time.time", return_value=self.now) as clock, \
                self.assertLogs("brief", level="WARNING"):
            for _ in range(3):
                self.assertTrue(process_next(self.db, client))
            self.assertFalse(process_next(self.db, client))
            self.assertEqual(len(calls), 3)
            self.assertEqual(state()["next_try"], self.now + 300)
            ingest(self.db, [self.cn], self.now, "cninfo_sh")
            self.assertTrue(process_next(self.db, client))
            with self.db.connect() as conn:
                self.assertEqual(conn.scalar(sa.select(documents.c.status).where(
                    documents.c.pdf_url != "")), "ready")
                self.assertEqual(conn.scalar(sa.select(sa.func.sum(documents.c.attempts)).where(
                    documents.c.em_code != "")), 3)
            clock.return_value += 300
            self.assertTrue(process_next(self.db, client))
            self.assertFalse(process_next(self.db, client))
            self.assertEqual(len(calls), 4)
            self.assertEqual(state()["next_try"], self.now + 900)
            clock.return_value += 600
            self.assertTrue(process_next(self.db, client))
            self.assertEqual((state()["failures"], state()["next_try"], state()["message"]), (0, 0, ""))
            self.assertTrue(process_next(self.db, client))

    def test_pdf_failures_count_even_if_publisher_succeeds(self):
        for i in range(4):
            code = f"123456789{i}"
            title = f"第{i}次回购公告"
            ingest(self.db, [dict(self.cn, announcementId=code, announcementTitle=title,
                                  adjunctUrl=self.cn["adjunctUrl"].replace("1234567890", code))],
                   self.now, "cninfo_sh")
            ingest(self.db, [dict(self.em, title="样本股份:" + title, art_code=self.em["art_code"] + str(i))],
                   self.now, "eastmoney")
        calls = []

        def handler(request):
            if request.url.host == "static.cninfo.com.cn":
                calls.append(request.url)
                return httpx.Response(502)
            return httpx.Response(200, json={"data": {"art_code": request.url.params["art_code"],
                                  "page_size": 1, "notice_content": "回购正文"}})
        with httpx.Client(transport=httpx.MockTransport(handler)) as client:
            for _ in range(4):
                self.assertTrue(process_next(self.db, client))
        self.assertEqual(len(calls), 3)
        with self.db.connect() as conn:
            self.assertEqual(conn.scalars(sa.select(documents.c.status)).all(), ["ready"] * 4)

    def test_individual_files_do_not_trip_breaker_and_rate_limits_survive_probe(self):
        def error(status, headers=None):
            return httpx.HTTPStatusError("status", request=httpx.Request("GET", "https://example.org"),
                                         response=httpx.Response(status, headers=headers))

        with patch("backend.documents.time.time", return_value=self.now) as clock:
            for exc in (httpx.ReadTimeout("slow"), httpx.ReadTimeout("slow"), error(404),
                        Unreadable("损坏的附件"), httpx.ReadTimeout("slow")):
                record_result(self.db, "pdf", exc)
            with self.db.connect() as conn:
                self.assertEqual(conn.scalar(sa.select(source_state.c.next_try)), 0)
                self.assertEqual(conn.scalar(sa.select(source_state.c.failures)), 1)
            with self.assertLogs("brief", level="WARNING"):
                record_result(self.db, "publisher", error(429, {"Retry-After": "2400"}))
                retry = sa.select(source_state.c.next_try).where(source_state.c.source == "publisher")
                with self.db.connect() as conn:
                    self.assertEqual(conn.scalar(retry), self.now + 2400)
                clock.return_value += 2400
                record_result(self.db, "publisher", httpx.ReadTimeout("slow"))
                with self.db.connect() as conn:
                    self.assertGreater(conn.scalar(retry), clock.return_value)

    def test_bad_attachment_paths_and_fake_pdf(self):
        for path in ["https://invalid.example/file.pdf", "../other.pdf",
                     "finalpage/2026-12-18/1234567891.PDF"]:
            with self.assertRaises(ValueError):
                parse_item(dict(self.cn, adjunctUrl=path), self.now, "cninfo_sh")
        url = CN_ROOT + self.cn["adjunctUrl"]
        for response in (httpx.Response(200, content=b"<script>html</script>",
                                        headers={"Content-Type": "application/pdf"}),
                         httpx.Response(200, content=b"%PDF-1.5\nincomplete"),
                         httpx.Response(200, headers={"Content-Length": str(MAX_BYTES + 1)}),
                         httpx.Response(302, headers={"location": "http://localhost/"})):
            with httpx.Client(transport=httpx.MockTransport(lambda req: response)) as client:
                with self.assertRaises((Unreadable, httpx.HTTPStatusError)):
                    download(client, url)
                with self.assertRaises(Unreadable):
                    download(client, "https://other.example/file.pdf")
        with self.assertRaises(Unreadable):
            extract_pdf(b"%PDF-1.5\nbroken\n%%EOF")

    def test_expired_claim_retry_and_partial_page(self):
        ingest(self.db, [self.cn], self.now, "cninfo_sz")
        with self.db.begin() as conn:
            conn.execute(documents.update().values(status="processing", next_try=self.now + 60))
        with httpx.Client(transport=httpx.MockTransport(lambda req: httpx.Response(503))) as client:
            self.assertFalse(process_next(self.db, client))
            with self.db.begin() as conn:
                conn.execute(documents.update().values(next_try=self.now - 1))
            with self.assertLogs("brief", level="WARNING"):
                self.assertTrue(process_next(self.db, client))
                self.assertFalse(process_next(self.db, client))
            self.assertEqual(self.job()["status"], "retry")
            with self.db.begin() as conn:
                conn.execute(documents.update().values(next_try=0))
                conn.execute(source_state.update().values(next_try=0))
            with patch("backend.documents.read_document", return_value={
                    "pages": ["公告内容", "", "落款"], "kind": "pdf", "ocr_pages": [3]}):
                self.assertTrue(process_next(self.db, client))
            self.assertEqual(self.job()["status"], "partial")
            self.assertEqual(self.job()["pages"][1], "")

    @patch("backend.documents.time.sleep")
    def test_provider_fallback_checks_identity_and_completeness(self, _):
        code = self.em["art_code"]

        def handler(request):
            if request.url.host == "static.cninfo.com.cn":
                return httpx.Response(200, content=b"html")
            part = int(request.url.params["page_index"])
            return httpx.Response(200, json={"data": {"art_code": code, "page_size": 2,
                                                      "notice_content": "正文" * 2500 if part == 1 else "末段"}})

        ingest(self.db, [self.cn], self.now, "cninfo_sh")
        ingest(self.db, [self.em], self.now, "eastmoney")
        with httpx.Client(transport=httpx.MockTransport(handler)) as client:
            process_next(self.db, client)
        job = self.job()
        self.assertEqual(job["kind"], "publisher")
        self.assertEqual("".join(job["pages"]), "正文" * 2500 + "末段")
        for art in (code, "AN20261218000000000"):
            data = {"art_code": art, "page_size": 2, "notice_content": "重复页面"}
            with httpx.Client(transport=httpx.MockTransport(lambda req: httpx.Response(200, json={"data": data}))) as client:
                with self.assertRaises(Unreadable):
                    publisher_text(client, code)

    def test_source_shapes_preserve_stock_codes(self):
        for source, payload in (("cninfo_sz", {"classifiedAnnouncements": [[self.cn]]}),
                                ("cninfo_sh", {"announcements": [self.cn]})):
            with httpx.Client(transport=httpx.MockTransport(lambda req: httpx.Response(200, json=payload))) as client:
                self.assertEqual(fetch_page(client, source, 1), [self.cn])
        ext = dict(stocks=[dict(symbol="sh600123", key="样本股份", market="cn"),
                           dict(symbol="159000", key="投资", market="fund")],
                   docurl="https://finance.sina.com.cn/example")
        flash = dict(id=5, rich_text="【样本股份获批重大合同】具体条款见公司披露。",
                     create_time=datetime.fromtimestamp(self.now, BEIJING).strftime("%Y-%m-%d %H:%M:%S"),
                     ext=json.dumps(ext), tag=[{"name": "电池"}])
        row = parse_item(flash, self.now, "sina")
        self.assertEqual(row["stocks"], [{"code": "600123", "name": "样本股份"}])
        self.assertEqual(row["industry"], "电池")
        self.assertIsNone(parse_item(dict(flash, is_delete=1), self.now, "sina"))

    @patch("backend.collector.fetch_page")
    def test_retry_after_and_later_page_recovery(self, fetch):
        def response(client, source, page):
            if source != "eastmoney":
                return []
            if page == 1:
                return [self.em]
            if page == 2:
                httpx.Response(429, headers={"Retry-After": "2300"},
                               request=httpx.Request("GET", "https://example.org")).raise_for_status()
        fetch.side_effect = response
        with self.assertLogs("brief", level="WARNING"):
            self.assertEqual(collect(self.db, scheduled=True), 1)
        with self.db.connect() as conn:
            east = conn.execute(sa.select(source_state).where(source_state.c.source == "eastmoney")).mappings().one()
            self.assertGreaterEqual(east["next_try"], self.now + 2300)
            self.assertEqual(east["resume_page"], 2)
        fetch.reset_mock()
        collect(self.db, scheduled=True)
        self.assertEqual(fetch.call_count, 0)
        with self.db.begin() as conn:
            conn.execute(source_state.update().where(source_state.c.source == "eastmoney").values(next_try=0))
        second = dict(self.em, art_code="AN20261218123456799", title="样本股份:关于股份回购的公告")
        fetch.side_effect = [[self.em], [second], []]
        self.assertEqual(collect(self.db, scheduled=True), 1)
        self.assertEqual(fetch.call_count, 3)

    @patch("backend.collector.SOURCES", {"sina": "新浪财经"})
    @patch("backend.collector.fetch_page")
    def test_gap_catches_up_with_overlap_and_front_page_refresh(self, fetch):
        stamp = datetime.fromtimestamp(self.now, BEIJING).strftime("%Y-%m-%d %H:%M:%S")

        def page(number):
            return [dict(id=number, create_time=stamp, rich_text=f"半导体板块涨幅达到{number}%")]

        with self.db.begin() as conn:
            conn.execute(source_state.insert().values(source="sina", head="1"))
        fetch.side_effect = [page(4), page(3), page(2)]
        self.assertEqual(collect(self.db, scheduled=True), 3)
        with self.db.connect() as conn:
            self.assertEqual(conn.scalar(sa.select(source_state.c.resume_page)), 4)
            self.assertEqual(conn.scalar(sa.select(source_runs.c.coverage)), "gap")
        fetch.reset_mock()
        fetch.side_effect = [page(5), page(2), page(1)]
        with patch("backend.collector.time.time", return_value=self.now + 185):
            self.assertEqual(collect(self.db, scheduled=True), 2)
        self.assertEqual([call.args[2] for call in fetch.call_args_list], [1, 3, 4])
        with self.db.connect() as conn:
            state = conn.execute(sa.select(source_state)).mappings().one()
            self.assertEqual((state["resume_page"], state["head"], state["message"]), (1, "5", ""))
            runs = conn.scalars(sa.select(source_runs.c.coverage).order_by(source_runs.c.started)).all()
            self.assertEqual(runs, ["gap", "overlap"])

    @patch("backend.collector.SOURCES", {"10jqka": "同花顺快讯"})
    @patch("backend.collector.fetch_page")
    def test_timeout_and_forbidden_wait_without_bypassing(self, fetch):
        for error in (httpx.ReadTimeout("timeout"), httpx.HTTPStatusError(
                "forbidden", request=httpx.Request("GET", "https://example.org"), response=httpx.Response(403))):
            fetch.side_effect = error
            with self.db.begin() as conn:
                conn.execute(source_state.update().values(next_try=0))
            with self.assertLogs("brief", level="WARNING"), self.assertRaises(RuntimeError):
                collect(self.db, scheduled=True)
            fetch.reset_mock()
            self.assertEqual(collect(self.db, scheduled=True), 0)
            fetch.assert_not_called()
        with self.db.connect() as conn:
            state = conn.execute(sa.select(source_state)).mappings().one()
            self.assertEqual(state["failures"], 2)
            self.assertGreaterEqual(state["next_try"], self.now + 900)
