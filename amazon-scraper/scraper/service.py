"""High-level scraping service: caching, ASIN validation, bulk jobs."""
from __future__ import annotations

import asyncio
import logging
import re
import time
import uuid
from dataclasses import dataclass, field

from .fetcher import BlockedError, Fetcher, NotFoundError
from .fx import convert_result
from .parser import parse_product
from .regions import REGIONS, resolve_region

ASIN_RE = re.compile(r"^[A-Z0-9]{10}$")


def normalize_asin(raw) -> str | None:
    if raw is None:
        return None
    s = str(raw).strip().upper()
    m = re.search(r"/(?:dp|gp/product|product)/([A-Z0-9]{10})", s)  # full URL given
    if m:
        return m.group(1)
    if s.isdigit() and len(s) < 10:  # Excel stripped leading zeros from ISBN-10 style ASIN
        s = s.zfill(10)
    return s if ASIN_RE.match(s) else None


class Scraper:
    def __init__(self, cache_ttl: int = 1800, **fetcher_kw):
        self.fetcher = Fetcher(**fetcher_kw)
        self.cache: dict[tuple[str, str], tuple[float, dict]] = {}
        self.cache_ttl = cache_ttl

    async def scrape(self, asin: str, region: str = "us", use_cache: bool = True) -> dict:
        region = resolve_region(region)
        a = normalize_asin(asin)
        if not a:
            return {"asin": asin, "region": region, "status": "error", "error": "Invalid ASIN"}
        key = (a, region)
        if use_cache and key in self.cache and time.time() - self.cache[key][0] < self.cache_ttl:
            return {**self.cache[key][1], "cached": True}
        t0 = time.perf_counter()
        try:
            html, url = await self.fetcher.get_product_html(a, region)
            data = parse_product(html, a, region, url, REGIONS[region]["currency"])
            if not data.get("title"):
                data.update(status="error", error="Page loaded but product data not found (possibly a blocked/odd layout)")
            else:
                data["status"] = "ok"
                await asyncio.to_thread(convert_result, data)
                self.cache[key] = (time.time(), data)
        except NotFoundError as e:
            data = {"asin": a, "region": region, "status": "not_found", "error": str(e)}
        except BlockedError as e:
            data = {"asin": a, "region": region, "status": "error", "error": str(e)}
        except Exception as e:
            data = {"asin": a, "region": region, "status": "error", "error": f"{type(e).__name__}: {e}"}
        data["elapsed_ms"] = int((time.perf_counter() - t0) * 1000)
        data["cached"] = False
        return data


@dataclass
class Job:
    id: str
    region: str
    asins: list[str]
    results: list[dict | None] = field(default_factory=list)
    done: int = 0
    status: str = "queued"
    created: float = field(default_factory=time.time)
    finished: float | None = None

    def summary(self) -> dict:
        ok = sum(1 for r in self.results if r and r.get("status") == "ok")
        return {
            "job_id": self.id, "status": self.status, "region": self.region,
            "total": len(self.asins), "done": self.done, "ok": ok, "failed": self.done - ok,
            "progress": round(100 * self.done / max(1, len(self.asins)), 1),
            "elapsed_s": round((self.finished or time.time()) - self.created, 1),
        }


class JobManager:
    """Runs bulk jobs in the background. If a Database is passed to create(), every result
    is also written to it (used by the UI only; API jobs pass db=None and stay in memory)."""

    def __init__(self, scraper: Scraper):
        self.scraper = scraper
        self.jobs: dict[str, Job] = {}

    def create(self, asins: list[str], region: str, db=None, source: str = "bulk",
               file_name: str | None = None) -> Job:
        region = resolve_region(region)
        job = Job(id=uuid.uuid4().hex[:12], region=region, asins=asins, results=[None] * len(asins))
        self.jobs[job.id] = job
        if db is not None:
            db.create_job(job.id, source, region, len(asins), file_name)
        asyncio.create_task(self._run(job, db))
        return job

    async def _run(self, job: Job, db=None):
        job.status = "running"

        async def save(i: int, res: dict):
            if db is not None:
                try:
                    await asyncio.to_thread(db.save_result, job.id, i, res)
                except Exception as e:  # never let a DB hiccup kill the scrape
                    res.setdefault("db_error", str(e))
                    logging.getLogger("uvicorn.error").error(
                        "DB save failed for job %s asin %s: %s", job.id, res.get("asin"), e)

        async def one(i: int, asin: str):
            res = await self.scraper.scrape(asin, job.region)
            await save(i, res)
            job.results[i] = res
            job.done += 1

        await asyncio.gather(*(one(i, a) for i, a in enumerate(job.asins)))
        # second pass: retry failures once more after a cool-down
        failed = [i for i, r in enumerate(job.results) if r and r.get("status") == "error"]
        if failed:
            await asyncio.sleep(3)
            retry = await asyncio.gather(*(self.scraper.scrape(job.asins[i], job.region, use_cache=False) for i in failed))
            for i, r in zip(failed, retry):
                if r.get("status") == "ok":
                    job.results[i] = r
                    await save(i, r)
        job.status = "completed"
        job.finished = time.time()
        if db is not None:
            s = job.summary()
            try:
                await asyncio.to_thread(db.finish_job, job.id, s["done"], s["ok"], s["failed"])
            except Exception:
                pass
