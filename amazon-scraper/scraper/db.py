"""Persistence for UI scrapes (single + bulk). The public API does NOT use this.

Schema (same idea as the reference `amazonasin` dump, extended for this project):

  scrape_jobs           one row per UI scrape (single or bulk upload)
  products              one row per (asin, region) - latest scraped core fields
  attribute_definitions every distinct Product Information attribute name (Brand, Material...)
  product_attributes    EAV values: product x attribute (+ the Amazon section it came from)
  job_items             which ASINs each job contained and their outcome

Why EAV for attributes (as in the reference): Amazon has hundreds of different attribute
names across categories (376 in an 82-product test), so one column per attribute in a
table is not workable; rows per attribute are. Changes vs. the reference:
  * products is unique on (asin, region): the same ASIN differs between amazon.com/.in/...
  * core fields (title, price, rating, ...) are real columns, so they are easy to query
  * product_attributes stores the section ("Item details", "Measurements", ...)
  * jobs + job_items so past UI runs can be listed and re-downloaded after a restart

DATABASE_URL examples:
  mysql+pymysql://user:pass@127.0.0.1:3306/amazon_scraper?charset=utf8mb4
  sqlite:///amazon_scraper.db   (default)
"""
from __future__ import annotations

import json
import logging
import os
import re
import threading
import time
from datetime import datetime, timezone
from pathlib import Path

from sqlalchemy import (BigInteger, Boolean, Column, DateTime, ForeignKey, Index, Integer, MetaData,
                        Numeric, String, Table, Text, UniqueConstraint, create_engine, delete, func,
                        insert, select, update)
from sqlalchemy.dialects.mysql import LONGTEXT
from sqlalchemy.engine import Engine
from sqlalchemy.exc import IntegrityError, OperationalError

log = logging.getLogger("uvicorn.error")

ROOT = Path(__file__).resolve().parent.parent
LongText = Text().with_variant(LONGTEXT(), "mysql")
ID = BigInteger().with_variant(Integer(), "sqlite")  # sqlite autoincrement needs INTEGER

metadata = MetaData()

scrape_jobs = Table(
    "scrape_jobs", metadata,
    Column("id", String(16), primary_key=True),
    Column("source", String(10), nullable=False),          # single | bulk
    Column("region", String(5), nullable=False),
    Column("file_name", String(255)),
    Column("total", Integer, nullable=False, default=0),
    Column("done", Integer, nullable=False, default=0),
    Column("ok", Integer, nullable=False, default=0),
    Column("failed", Integer, nullable=False, default=0),
    Column("status", String(12), nullable=False, default="running"),
    Column("created_at", DateTime, nullable=False),
    Column("finished_at", DateTime),
    mysql_engine="InnoDB", mysql_charset="utf8mb4", mysql_collate="utf8mb4_general_ci",
)

products = Table(
    "products", metadata,
    Column("id", ID, primary_key=True, autoincrement=True),
    Column("asin", String(20), nullable=False),
    Column("region", String(5), nullable=False),
    Column("title", Text),
    Column("brand", String(255)),
    Column("price", Numeric(14, 2)),
    Column("price_text", String(64)),
    Column("list_price", Numeric(14, 2)),
    Column("discount", String(32)),
    Column("currency", String(8)),
    Column("rating", Numeric(3, 1)),
    Column("reviews_count", Integer),
    Column("availability", Text),
    Column("in_stock", Boolean),
    Column("seller", String(255)),
    Column("ships_from", String(255)),
    Column("best_sellers_rank", Text),
    Column("categories", Text),          # JSON list
    Column("description", LongText),     # "About this item" bullets
    Column("features", LongText),        # product description / A+ text
    Column("main_image", Text),
    Column("images", LongText),          # JSON list
    Column("variation_asins", Text),     # JSON list
    Column("url", Text),
    Column("last_job_id", String(16)),
    Column("scraped_at", DateTime),
    Column("created_at", DateTime),
    Column("updated_at", DateTime),
    UniqueConstraint("asin", "region", name="products_asin_region_unique"),
    mysql_engine="InnoDB", mysql_charset="utf8mb4", mysql_collate="utf8mb4_general_ci",
)

attribute_definitions = Table(
    "attribute_definitions", metadata,
    Column("id", ID, primary_key=True, autoincrement=True),
    Column("attribute_name", String(255), nullable=False),
    Column("normalized_key", String(255), nullable=False, unique=True),
    Column("created_at", DateTime),
    Column("updated_at", DateTime),
    mysql_engine="InnoDB", mysql_charset="utf8mb4", mysql_collate="utf8mb4_general_ci",
)

product_attributes = Table(
    "product_attributes", metadata,
    Column("id", ID, primary_key=True, autoincrement=True),
    Column("product_id", ID, ForeignKey("products.id", ondelete="CASCADE"), nullable=False),
    Column("attribute_id", ID, ForeignKey("attribute_definitions.id", ondelete="CASCADE"), nullable=False),
    Column("section", String(100)),
    Column("value", LongText),
    Column("created_at", DateTime),
    Column("updated_at", DateTime),
    UniqueConstraint("product_id", "attribute_id", name="product_attributes_product_id_attribute_id_unique"),
    mysql_engine="InnoDB", mysql_charset="utf8mb4", mysql_collate="utf8mb4_general_ci",
)

job_items = Table(
    "job_items", metadata,
    Column("id", ID, primary_key=True, autoincrement=True),
    Column("job_id", String(16), ForeignKey("scrape_jobs.id", ondelete="CASCADE"), nullable=False),
    Column("position", Integer, nullable=False),
    Column("asin", String(20), nullable=False),
    Column("product_id", ID, ForeignKey("products.id", ondelete="SET NULL")),
    Column("status", String(12), nullable=False),      # ok | not_found | error
    Column("error", Text),
    Column("elapsed_ms", Integer),
    Column("created_at", DateTime),
    UniqueConstraint("job_id", "position", name="job_items_job_position_unique"),
    Index("job_items_asin_index", "asin"),
    mysql_engine="InnoDB", mysql_charset="utf8mb4", mysql_collate="utf8mb4_general_ci",
)

CORE = ["title", "brand", "price", "price_text", "list_price", "discount", "currency", "rating",
        "reviews_count", "availability", "in_stock", "seller", "ships_from", "best_sellers_rank",
        "description", "features", "main_image", "url"]
JSON_COLS = ["categories", "images", "variation_asins"]


def _now() -> datetime:
    return datetime.now(timezone.utc).replace(tzinfo=None)


def normalize_key(name: str) -> str:
    return re.sub(r"[^a-z0-9]+", "_", name.lower()).strip("_")[:255]


class Database:
    def __init__(self, url: str | None = None):
        url = url or os.getenv("DATABASE_URL") or f"sqlite:///{ROOT / 'amazon_scraper.db'}"
        kw = {"pool_pre_ping": True, "pool_recycle": 3600}
        if url.startswith("sqlite"):
            kw = {"connect_args": {"check_same_thread": False}}
        self.engine: Engine = create_engine(url, future=True, **kw)
        self.url = self.engine.url.render_as_string(hide_password=True)
        metadata.create_all(self.engine)
        self._attr_ids: dict[str, int] = {}
        # Writes are serialized: parallel scrapes saving the same new attribute names
        # (e.g. "Brand") otherwise deadlock on MySQL. Each save takes a few ms.
        self._write_lock = threading.Lock()

    # ---------- jobs ----------
    def create_job(self, job_id: str, source: str, region: str, total: int, file_name: str | None = None):
        with self.engine.begin() as c:
            c.execute(insert(scrape_jobs).values(id=job_id, source=source, region=region, file_name=file_name,
                                                 total=total, done=0, ok=0, failed=0, status="running",
                                                 created_at=_now()))

    def finish_job(self, job_id: str, done: int, ok: int, failed: int):
        with self.engine.begin() as c:
            c.execute(update(scrape_jobs).where(scrape_jobs.c.id == job_id).values(
                done=done, ok=ok, failed=failed, status="completed", finished_at=_now()))

    def update_job_progress(self, job_id: str, done: int, ok: int, failed: int):
        with self.engine.begin() as c:
            c.execute(update(scrape_jobs).where(scrape_jobs.c.id == job_id).values(done=done, ok=ok, failed=failed))

    def list_jobs(self, limit: int = 50) -> list[dict]:
        with self.engine.connect() as c:
            rows = c.execute(select(scrape_jobs).order_by(scrape_jobs.c.created_at.desc()).limit(limit)).mappings()
            return [{**r, "created_at": r["created_at"].isoformat() + "Z",
                     "finished_at": r["finished_at"].isoformat() + "Z" if r["finished_at"] else None} for r in rows]

    def get_job(self, job_id: str) -> dict | None:
        with self.engine.connect() as c:
            r = c.execute(select(scrape_jobs).where(scrape_jobs.c.id == job_id)).mappings().first()
            return dict(r) if r else None

    # ---------- save one scrape result ----------
    def _attr_id(self, c, name: str) -> int:
        key = normalize_key(name)
        if key in self._attr_ids:
            return self._attr_ids[key]
        row = c.execute(select(attribute_definitions.c.id).where(attribute_definitions.c.normalized_key == key)).first()
        if row:
            aid = row[0]
        else:
            now = _now()
            aid = c.execute(insert(attribute_definitions).values(
                attribute_name=name[:255], normalized_key=key, created_at=now, updated_at=now)).inserted_primary_key[0]
        self._attr_ids[key] = aid
        return aid

    def save_result(self, job_id: str, position: int, res: dict):
        for attempt in range(4):
            try:
                with self._write_lock:
                    return self._save_result(job_id, position, res)
            except (OperationalError, IntegrityError) as e:
                self._attr_ids.clear()  # ids cached inside a rolled-back transaction are invalid
                code = getattr(getattr(e, "orig", None), "args", [None])[0]
                if code in (1213, 1205, 1062) and attempt < 3:  # deadlock / lock timeout / duplicate
                    time.sleep(0.2 * (attempt + 1))
                    continue
                raise

    def _save_result(self, job_id: str, position: int, res: dict):
        now = _now()
        with self.engine.begin() as c:
            product_id = None
            if res.get("status") == "ok":
                vals = {k: res.get(k) for k in CORE}
                for k in JSON_COLS:
                    vals[k] = json.dumps(res.get(k) or [], ensure_ascii=False)
                for k in ("brand", "seller", "ships_from"):
                    if vals.get(k):
                        vals[k] = vals[k][:255]
                vals.update(last_job_id=job_id, scraped_at=now, updated_at=now)
                existing = c.execute(select(products.c.id).where(
                    products.c.asin == res["asin"], products.c.region == res["region"])).first()
                if existing:
                    product_id = existing[0]
                    c.execute(update(products).where(products.c.id == product_id).values(**vals))
                else:
                    product_id = c.execute(insert(products).values(
                        asin=res["asin"], region=res["region"], created_at=now, **vals)).inserted_primary_key[0]
                # replace attributes with the fresh set
                c.execute(delete(product_attributes).where(product_attributes.c.product_id == product_id))
                rows, seen = [], set()
                for section, kv in (res.get("detail_sections") or {}).items():
                    for name, value in kv.items():
                        aid = self._attr_id(c, name)
                        if aid in seen:
                            continue
                        seen.add(aid)
                        rows.append({"product_id": product_id, "attribute_id": aid, "section": section[:100],
                                     "value": value, "created_at": now, "updated_at": now})
                if rows:
                    c.execute(insert(product_attributes), rows)
            c.execute(delete(job_items).where(job_items.c.job_id == job_id, job_items.c.position == position))
            c.execute(insert(job_items).values(job_id=job_id, position=position, asin=res.get("asin") or "",
                                               product_id=product_id, status=res.get("status") or "error",
                                               error=res.get("error"), elapsed_ms=res.get("elapsed_ms"),
                                               created_at=now))

    # ---------- load ----------
    def _products_by_id(self, c, ids: list[int]) -> dict[int, dict]:
        if not ids:
            return {}
        out: dict[int, dict] = {}
        for r in c.execute(select(products).where(products.c.id.in_(ids))).mappings():
            d = dict(r)
            for k in JSON_COLS:
                try:
                    d[k] = json.loads(d[k] or "[]")
                except ValueError:
                    d[k] = []
            for k in ("price", "list_price", "rating"):
                d[k] = float(d[k]) if d[k] is not None else None
            d["about_this_item"] = [l.lstrip("• ").strip() for l in (d.get("description") or "").split("\n") if l.strip()]
            d["details"], d["detail_sections"] = {}, {}
            d["scraped_at"] = d["scraped_at"].isoformat() + "Z" if d["scraped_at"] else None
            for k in ("created_at", "updated_at"):
                d.pop(k, None)
            out[d.pop("id")] = d
        q = (select(product_attributes.c.product_id, product_attributes.c.section, product_attributes.c.value,
                    attribute_definitions.c.attribute_name)
             .join(attribute_definitions, attribute_definitions.c.id == product_attributes.c.attribute_id)
             .where(product_attributes.c.product_id.in_(ids)).order_by(product_attributes.c.id))
        for pid, section, value, name in c.execute(q):
            p = out[pid]
            p["details"][name] = value
            p["detail_sections"].setdefault(section or "Product information", {})[name] = value
        return out

    def job_results(self, job_id: str) -> list[dict]:
        with self.engine.connect() as c:
            items = list(c.execute(select(job_items).where(job_items.c.job_id == job_id)
                                   .order_by(job_items.c.position)).mappings())
            prods = self._products_by_id(c, [i["product_id"] for i in items if i["product_id"]])
            job = c.execute(select(scrape_jobs.c.region).where(scrape_jobs.c.id == job_id)).first()
        region = job[0] if job else None
        out = []
        for i in items:
            if i["product_id"] and i["product_id"] in prods:
                out.append({**prods[i["product_id"]], "status": i["status"], "elapsed_ms": i["elapsed_ms"]})
            else:
                out.append({"asin": i["asin"], "region": region, "status": i["status"], "error": i["error"]})
        return out

    def list_products(self, q: str | None = None, region: str | None = None, limit: int = 100, offset: int = 0) -> dict:
        cols = [products.c.id, products.c.asin, products.c.region, products.c.title, products.c.brand,
                products.c.price_text, products.c.rating, products.c.reviews_count, products.c.in_stock,
                products.c.main_image, products.c.url, products.c.scraped_at]
        stmt = select(*cols)
        cnt = select(func.count()).select_from(products)
        conds = []
        if region:
            conds.append(products.c.region == region)
        if q:
            like = f"%{q}%"
            conds.append(products.c.asin.like(like) | products.c.title.like(like) | products.c.brand.like(like))
        for cond in conds:
            stmt, cnt = stmt.where(cond), cnt.where(cond)
        with self.engine.connect() as c:
            total = c.execute(cnt).scalar()
            rows = c.execute(stmt.order_by(products.c.scraped_at.desc()).limit(limit).offset(offset)).mappings()
            items = [{**r, "rating": float(r["rating"]) if r["rating"] is not None else None,
                      "scraped_at": r["scraped_at"].isoformat() + "Z" if r["scraped_at"] else None} for r in rows]
        return {"total": total, "items": items}

    def get_product(self, asin: str, region: str) -> dict | None:
        with self.engine.connect() as c:
            row = c.execute(select(products.c.id).where(products.c.asin == asin, products.c.region == region)).first()
            if not row:
                return None
            return {**self._products_by_id(c, [row[0]])[row[0]], "status": "ok"}
