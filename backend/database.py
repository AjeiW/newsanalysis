import os
from pathlib import Path

import sqlalchemy as sa
from sqlalchemy.dialects import postgresql, sqlite

metadata = sa.MetaData()
users = sa.Table(
    "users", metadata,
    sa.Column("email", sa.String(254), primary_key=True),
    sa.Column("stocks", sa.JSON, nullable=False, default=list),
    sa.Column("industries", sa.JSON, nullable=False, default=list),
    sa.Column("enabled", sa.Boolean, nullable=False, default=False),
    sa.Column("remind_at", sa.String(5), nullable=False, default="08:30"),
)
# Directory snapshots can be replaced without deleting a user's watchlist or NAV history.
funds = sa.Table(
    "funds", metadata,
    sa.Column("code", sa.String(6), primary_key=True),
    sa.Column("name", sa.Text, nullable=False),
    sa.Column("kind", sa.Text, nullable=False),
    sa.Column("initials", sa.Text, nullable=False),
    sa.Column("market", sa.String(16), nullable=False),
)
fund_watch = sa.Table(
    "fund_watch", metadata,
    sa.Column("email", sa.ForeignKey("users.email"), primary_key=True),
    sa.Column("code", sa.String(6), primary_key=True),
)
position_lots = sa.Table(
    "position_lots", metadata,
    sa.Column("email", sa.ForeignKey("users.email"), primary_key=True),
    sa.Column("id", sa.String(36), primary_key=True),
    sa.Column("code", sa.String(6), nullable=False),
    sa.Column("version", sa.Integer, nullable=False),
    sa.Column("payload", sa.JSON, nullable=False),
)
position_events = sa.Table(
    "position_events", metadata,
    sa.Column("seq", sa.Integer, primary_key=True),
    sa.Column("email", sa.ForeignKey("users.email"), nullable=False),
    sa.Column("id", sa.String(36), nullable=False),
    sa.Column("code", sa.String(6), nullable=False),
    sa.Column("channel", sa.String(16), nullable=False),
    sa.Column("payload", sa.JSON, nullable=False),
    sa.UniqueConstraint("email", "id"),
)
risk_plans = sa.Table(
    "risk_plans", metadata,
    sa.Column("email", sa.ForeignKey("users.email"), primary_key=True),
    sa.Column("version", sa.Integer, nullable=False),
    sa.Column("payload", sa.JSON, nullable=False),
)
position_reviews = sa.Table(
    "position_reviews", metadata,
    sa.Column("email", sa.ForeignKey("users.email"), primary_key=True),
    sa.Column("id", sa.String(36), primary_key=True),
    sa.Column("created", sa.BigInteger, nullable=False),
    sa.Column("payload", sa.JSON, nullable=False),
)
fund_details = sa.Table(
    "fund_details", metadata,
    sa.Column("code", sa.String(6), primary_key=True),
    sa.Column("profile", sa.JSON, nullable=False, default=dict),
    sa.Column("profile_at", sa.BigInteger, nullable=False, default=0),
    sa.Column("full_at", sa.BigInteger, nullable=False, default=0),
    sa.Column("checked_at", sa.BigInteger, nullable=False, default=0),
    sa.Column("next_try", sa.BigInteger, nullable=False, default=0),
    sa.Column("message", sa.Text, nullable=False, default=""),
)
fund_trade_rules = sa.Table(
    "fund_trade_rules", metadata,
    sa.Column("code", sa.String(6), primary_key=True),
    sa.Column("fetched", sa.BigInteger, primary_key=True),
    sa.Column("checked", sa.BigInteger, nullable=False),
    sa.Column("terms", sa.JSON, nullable=False),
)
fund_series = sa.Table(
    "fund_series", metadata,
    sa.Column("resource", sa.String(48), primary_key=True),
    sa.Column("fetched", sa.BigInteger, primary_key=True),
    sa.Column("checked", sa.BigInteger, nullable=False),
    sa.Column("payload", sa.JSON, nullable=False),
)
fund_observations = sa.Table(
    "fund_observations", metadata,
    sa.Column("code", sa.String(6), primary_key=True),
    sa.Column("day", sa.String(10), primary_key=True),
    sa.Column("kind", sa.String(12), primary_key=True),
    sa.Column("version", sa.String(24), primary_key=True),
    sa.Column("recorded", sa.BigInteger, nullable=False),
    sa.Column("payload", sa.JSON, nullable=False),
)
fund_navs = sa.Table(
    "fund_navs", metadata,
    sa.Column("code", sa.String(6), primary_key=True),
    sa.Column("day", sa.String(10), primary_key=True),
    sa.Column("fetched", sa.BigInteger, primary_key=True),
    sa.Column("unit", sa.String(32), nullable=False),
    sa.Column("total", sa.String(32)),
    sa.Column("change", sa.String(32)),
    sa.Column("source", sa.String(24), nullable=False),
)
codes = sa.Table(
    "login_codes", metadata,
    sa.Column("email", sa.String(254), primary_key=True),
    sa.Column("digest", sa.String(64), nullable=False),
    sa.Column("created", sa.BigInteger, nullable=False),
    sa.Column("tries", sa.Integer, nullable=False, default=0),
)
sessions = sa.Table(
    "sessions", metadata,
    sa.Column("digest", sa.String(64), primary_key=True),
    sa.Column("email", sa.ForeignKey("users.email"), nullable=False),
    sa.Column("expires", sa.BigInteger, nullable=False),
    sa.Column("installation", sa.String(36), unique=True, nullable=False),
)
reports = sa.Table(
    "reports", metadata,
    sa.Column("id", sa.String(64), primary_key=True),
    sa.Column("source", sa.String(32), nullable=False),
    sa.Column("title", sa.Text, nullable=False),
    sa.Column("content", sa.Text, nullable=False),
    sa.Column("url", sa.Text, nullable=False),
    sa.Column("stocks", sa.JSON, nullable=False),
    sa.Column("industry", sa.Text, nullable=False),
    sa.Column("importance", sa.Integer, nullable=False),
    sa.Column("published", sa.BigInteger, nullable=False),
)
sa.Index("report_order", reports.c.published, reports.c.id)
report_meta = sa.Table(
    "report_meta", metadata,
    sa.Column("report_id", sa.ForeignKey("reports.id"), primary_key=True),
    sa.Column("event_id", sa.ForeignKey("reports.id"), index=True),
    sa.Column("category", sa.String(16), nullable=False),
    sa.Column("reasons", sa.JSON, nullable=False),
    sa.Column("original", sa.JSON, nullable=False),
)
documents = sa.Table(
    "documents", metadata,
    sa.Column("id", sa.String(64), primary_key=True),
    sa.Column("pdf_url", sa.Text, nullable=False, default=""),
    sa.Column("em_code", sa.String(40), nullable=False, default=""),
    sa.Column("priority", sa.Integer, nullable=False),
    sa.Column("published", sa.BigInteger, nullable=False),
    sa.Column("status", sa.String(16), nullable=False, default="queued"),
    sa.Column("attempts", sa.Integer, nullable=False, default=0),
    sa.Column("next_try", sa.BigInteger, nullable=False, default=0),
    sa.Column("message", sa.Text, nullable=False, default=""),
    sa.Column("kind", sa.String(16), nullable=False, default=""),
    sa.Column("parser_version", sa.String(48), nullable=False, server_default=""),
    sa.Column("checksum", sa.String(64), nullable=False, default=""),
    sa.Column("pages", sa.JSON, nullable=False, default=list),
    sa.Column("ocr_pages", sa.JSON, nullable=False, default=list),
)
sa.Index("document_queue", documents.c.status, documents.c.next_try)
document_refs = sa.Table(
    "document_refs", metadata,
    sa.Column("report_id", sa.ForeignKey("reports.id"), primary_key=True),
    sa.Column("document_id", sa.ForeignKey("documents.id"), nullable=False, index=True),
)
source_state = sa.Table(
    "source_state", metadata,
    sa.Column("source", sa.String(24), primary_key=True),
    sa.Column("last_ok", sa.BigInteger, nullable=False, default=0),
    sa.Column("failures", sa.Integer, nullable=False, default=0),
    sa.Column("next_try", sa.BigInteger, nullable=False, default=0),
    sa.Column("message", sa.Text, nullable=False, default=""),
    sa.Column("received", sa.Integer, nullable=False, default=0),
    sa.Column("inserted", sa.Integer, nullable=False, default=0),
    sa.Column("resume_page", sa.Integer, nullable=False, default=1),
    sa.Column("head", sa.String(80), nullable=False, default=""),
)
source_runs = sa.Table(
    "source_runs", metadata,
    sa.Column("source", sa.String(24), primary_key=True),
    sa.Column("started", sa.BigInteger, primary_key=True),
    sa.Column("received", sa.Integer, nullable=False),
    sa.Column("inserted", sa.Integer, nullable=False),
    sa.Column("invalid", sa.Integer, nullable=False),
    sa.Column("coverage", sa.String(16), nullable=False),
)
digests = sa.Table(
    "daily_digest", metadata,
    sa.Column("email", sa.ForeignKey("users.email"), primary_key=True),
    sa.Column("day", sa.String(10), primary_key=True),
    sa.Column("report_id", sa.ForeignKey("reports.id"), nullable=False),
    sa.Column("title", sa.Text, nullable=False),
    sa.Column("count", sa.Integer, nullable=False),
)
receipts = sa.Table(
    "receipts", metadata,
    sa.Column("email", sa.ForeignKey("users.email"), primary_key=True),
    sa.Column("day", sa.String(10), primary_key=True),
    sa.Column("installation", sa.String(36), primary_key=True),
)
devices = sa.Table(
    "push_devices", metadata,
    sa.Column("session", sa.String(64), primary_key=True),
    sa.Column("token", sa.Text, nullable=False),
    sa.Column("sent_day", sa.String(10)),
    sa.Column("retry_after", sa.BigInteger, nullable=False, default=0),
)


def engine_for(url=None):
    local = Path(__file__).with_name("brief.sqlite3").as_posix()
    engine = sa.create_engine(url or os.getenv("DATABASE_URL", f"sqlite:///{local}"),
                              pool_pre_ping=True, hide_parameters=True)
    metadata.create_all(engine)
    if "parser_version" not in {c["name"] for c in sa.inspect(engine).get_columns("documents")}:
        with engine.begin() as conn:
            conn.exec_driver_sql("ALTER TABLE documents ADD COLUMN parser_version VARCHAR(48) NOT NULL DEFAULT ''")
    return engine


def insert_once(conn, table, values):
    insert = postgresql.insert if conn.dialect.name == "postgresql" else sqlite.insert
    return conn.execute(insert(table).values(**values).on_conflict_do_nothing()).rowcount
