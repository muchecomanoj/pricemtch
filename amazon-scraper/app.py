"""Amazon Product Scraper - REST API + Web UI.

Run:  python app.py      (or: uvicorn app:app --host 0.0.0.0 --port 8000)
Docs: http://localhost:8000/docs     UI: http://localhost:8000/
"""
from __future__ import annotations

import os
from contextlib import asynccontextmanager
from pathlib import Path

from fastapi import FastAPI, File, Form, HTTPException, Query, UploadFile
from fastapi.responses import FileResponse, JSONResponse, Response
from pydantic import BaseModel, Field

import asyncio
import logging
import uuid

from scraper.db import Database
from scraper.excel import read_asins, results_to_xlsx, template_xlsx
from scraper.regions import REGIONS, resolve_region
from scraper.service import JobManager, Scraper

BASE = Path(__file__).resolve().parent

# minimal .env support (KEY=VALUE per line), e.g. DATABASE_URL=mysql+pymysql://...
_env = BASE / ".env"
if _env.exists():
    for _line in _env.read_text(encoding="utf-8").splitlines():
        if "=" in _line and not _line.lstrip().startswith("#"):
            _k, _v = _line.split("=", 1)
            os.environ.setdefault(_k.strip(), _v.strip().strip('"').strip("'"))

MAX_BULK = int(os.getenv("MAX_BULK", "5000"))

scraper = Scraper(
    pool_size=int(os.getenv("POOL_SIZE", "8")),            # identities per region
    max_concurrency=int(os.getenv("CONCURRENCY", "16")),   # parallel requests in flight
    min_delay=float(os.getenv("MIN_DELAY", "1.0")),        # seconds between hits per identity
    max_retries=int(os.getenv("MAX_RETRIES", "4")),
)
jobs = JobManager(scraper)

# Database is used ONLY by the UI routes (/ui/...). The /api/... routes never touch it.
db: Database | None = None
db_error: str | None = None
try:
    db = Database()
    logging.getLogger("uvicorn.error").info("UI database: %s", db.url)
except Exception as e:  # API keeps working even if the DB is down / misconfigured
    db_error = f"{type(e).__name__}: {e}"
    logging.getLogger("uvicorn.error").error("UI database unavailable: %s", db_error)


def _db() -> Database:
    if db is None:
        raise HTTPException(503, f"Database unavailable: {db_error}")
    return db


@asynccontextmanager
async def lifespan(_app):
    yield
    await scraper.fetcher.close()


app = FastAPI(title="Amazon Product Scraper", version="1.0", lifespan=lifespan)


def _region(region: str) -> str:
    try:
        return resolve_region(region)
    except ValueError as e:
        raise HTTPException(400, str(e))


# ---------------- API ----------------
@app.get("/api/regions")
def regions():
    return {k: {"domain": v["domain"], "currency": v["currency"]} for k, v in REGIONS.items()}


@app.get("/api/product/{asin}")
async def product(asin: str, region: str = Query("us", description="us, uk, de, in, jp, ..."),
                  fresh: bool = Query(False, description="bypass cache")):
    """Scrape a single ASIN."""
    res = await scraper.scrape(asin, _region(region), use_cache=not fresh)
    code = {"ok": 200, "not_found": 404}.get(res.get("status"), 502)
    if res.get("error") == "Invalid ASIN":
        code = 400
    return JSONResponse(res, status_code=code)


class BulkRequest(BaseModel):
    asins: list[str] = Field(..., examples=[["B0BSHF7WHW", "B09G9FPHY6"]])
    region: str = "us"
    wait: bool = Field(False, description="true = block and return results; false = return job id")


@app.post("/api/bulk")
async def bulk_json(req: BulkRequest):
    """Bulk scrape from a JSON list of ASINs."""
    from scraper.service import normalize_asin
    asins = list(dict.fromkeys(a for a in (normalize_asin(x) for x in req.asins) if a))
    if not asins:
        raise HTTPException(400, "No valid ASINs")
    if len(asins) > MAX_BULK:
        raise HTTPException(400, f"Max {MAX_BULK} ASINs per job")
    job = jobs.create(asins, _region(req.region))
    if req.wait:
        await _wait_done(job, 1800)
        return {**job.summary(), "results": _all_results(job)}
    return job.summary()


@app.post("/api/bulk/upload")
async def bulk_upload(file: UploadFile = File(...), region: str = Form("us")):
    """Upload .xlsx / .csv with an 'asin' column (or ASINs / product URLs in any cell)."""
    content = await file.read()
    try:
        asins, invalid = read_asins(file.filename or "", content)
    except Exception as e:
        raise HTTPException(400, f"Could not read file: {e}")
    if not asins:
        raise HTTPException(400, "No valid ASINs found in file")
    if len(asins) > MAX_BULK:
        raise HTTPException(400, f"Max {MAX_BULK} ASINs per job (file has {len(asins)})")
    job = jobs.create(asins, _region(region))
    return {**job.summary(), "invalid_values": invalid[:50]}


def _job(job_id: str):
    job = jobs.jobs.get(job_id)
    if not job:
        raise HTTPException(404, "Job not found")
    return job


async def _wait_done(job, timeout: float) -> bool:
    """Wait (non-blocking for the server) until the job finishes or timeout passes."""
    loop = asyncio.get_running_loop()
    end = loop.time() + max(0.0, timeout)
    while job.status != "completed" and loop.time() < end:
        await asyncio.sleep(0.25)
    return job.status == "completed"


def _all_results(job) -> list[dict]:
    """Every input ASIN, in input order. Ones still being scraped are status='pending',
    so a client never mistakes an unfinished ASIN for 'not found'."""
    return [r if r else {"asin": a, "region": job.region, "status": "pending"}
            for a, r in zip(job.asins, job.results)]


@app.get("/api/jobs/{job_id}")
async def job_status(job_id: str, include_results: bool = False,
                     wait: bool | None = Query(None, description="wait until the job finishes before answering. "
                                                     "Default: true when include_results=true, else false"),
                     timeout: float = Query(600, ge=0, le=1800, description="max seconds to wait")):
    """Job progress. With include_results=true the call waits for the job to finish (up to `timeout`
    seconds), so the results are complete. If it is still running after the timeout, unfinished
    ASINs are returned with status "pending" and the response code is 202."""
    job = _job(job_id)
    if wait is None:
        wait = include_results
    if wait:
        await _wait_done(job, timeout)
    out = job.summary()
    if include_results:
        out["results"] = _all_results(job)
    return JSONResponse(out, status_code=200 if job.status == "completed" else 202)


@app.get("/api/jobs/{job_id}/download")
async def job_download(job_id: str, format: str = Query("xlsx", pattern="^(xlsx|json)$"),
                       timeout: float = Query(600, ge=0, le=1800, description="max seconds to wait for the job")):
    """Download results. Waits for the job to finish first (up to `timeout` seconds)."""
    job = _job(job_id)
    if not await _wait_done(job, timeout):
        raise HTTPException(409, f"Job still running ({job.done}/{len(job.asins)} done) - try again later")
    results = _all_results(job)
    if format == "json":
        return JSONResponse(results, headers={"Content-Disposition": f'attachment; filename="amazon_{job.region}_{job.id}.json"'})
    return Response(results_to_xlsx(results),
                    media_type="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                    headers={"Content-Disposition": f'attachment; filename="amazon_{job.region}_{job.id}.xlsx"'})


@app.get("/api/template")
def template():
    return Response(template_xlsx(), media_type="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                    headers={"Content-Disposition": 'attachment; filename="asin_template.xlsx"'})


@app.get("/api/stats")
def stats():
    return {**scraper.fetcher.stats, "cached_items": len(scraper.cache),
            "proxies": len([p for p in scraper.fetcher.proxies if p]), "jobs": len(jobs.jobs)}


# ---------------- UI routes (saved to the database, hidden from API docs) ----------------
@app.get("/ui/product/{asin}", include_in_schema=False)
async def ui_product(asin: str, region: str = "us", fresh: bool = False):
    d = _db()
    region = _region(region)
    res = await scraper.scrape(asin, region, use_cache=not fresh)
    job_id = uuid.uuid4().hex[:12]
    ok = res.get("status") == "ok"

    def persist():
        d.create_job(job_id, "single", region, 1)
        d.save_result(job_id, 0, res)
        d.finish_job(job_id, 1, int(ok), int(not ok))

    try:
        await asyncio.to_thread(persist)
        res = {**res, "job_id": job_id, "saved": True}
    except Exception as e:
        res = {**res, "saved": False, "db_error": str(e)}
    return res


@app.post("/ui/bulk/upload", include_in_schema=False)
async def ui_bulk_upload(file: UploadFile = File(...), region: str = Form("us")):
    d = _db()
    content = await file.read()
    try:
        asins, invalid = read_asins(file.filename or "", content)
    except Exception as e:
        raise HTTPException(400, f"Could not read file: {e}")
    if not asins:
        raise HTTPException(400, "No valid ASINs found in file")
    if len(asins) > MAX_BULK:
        raise HTTPException(400, f"Max {MAX_BULK} ASINs per job (file has {len(asins)})")
    job = jobs.create(asins, _region(region), db=d, source="bulk", file_name=file.filename)
    return {**job.summary(), "invalid_values": invalid[:50]}


@app.get("/ui/jobs/{job_id}", include_in_schema=False)
async def ui_job(job_id: str, include_results: bool = False):
    live = jobs.jobs.get(job_id)
    if live and live.status != "completed":  # still running: serve live progress from memory
        out = live.summary()
        if include_results:
            out["results"] = [r for r in live.results if r]
        return out
    d = _db()
    j = await asyncio.to_thread(d.get_job, job_id)
    if not j:
        raise HTTPException(404, "Job not found")
    out = {"job_id": j["id"], "status": j["status"], "region": j["region"], "total": j["total"],
           "done": j["done"], "ok": j["ok"], "failed": j["failed"], "file_name": j["file_name"],
           "progress": round(100 * j["done"] / max(1, j["total"]), 1),
           "elapsed_s": round(((j["finished_at"] or j["created_at"]) - j["created_at"]).total_seconds(), 1)}
    if include_results:
        out["results"] = await asyncio.to_thread(d.job_results, job_id)
    return out


@app.get("/ui/jobs/{job_id}/download", include_in_schema=False)
async def ui_job_download(job_id: str, format: str = Query("xlsx", pattern="^(xlsx|json)$")):
    d = _db()
    j = await asyncio.to_thread(d.get_job, job_id)
    if not j:
        raise HTTPException(404, "Job not found")
    results = await asyncio.to_thread(d.job_results, job_id)
    name = f"amazon_{j['region']}_{job_id}"
    if format == "json":
        return JSONResponse(results, headers={"Content-Disposition": f'attachment; filename="{name}.json"'})
    return Response(results_to_xlsx(results),
                    media_type="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                    headers={"Content-Disposition": f'attachment; filename="{name}.xlsx"'})


@app.get("/ui/history/jobs", include_in_schema=False)
async def ui_history_jobs(limit: int = 50):
    return await asyncio.to_thread(_db().list_jobs, min(limit, 500))


@app.get("/ui/history/products", include_in_schema=False)
async def ui_history_products(q: str | None = None, region: str | None = None, limit: int = 50, offset: int = 0):
    return await asyncio.to_thread(_db().list_products, q, region or None, min(limit, 500), offset)


@app.get("/ui/history/products/{region}/{asin}", include_in_schema=False)
async def ui_saved_product(region: str, asin: str):
    p = await asyncio.to_thread(_db().get_product, asin.upper(), _region(region))
    if not p:
        raise HTTPException(404, "Not in database")
    return p


@app.get("/ui/db-status", include_in_schema=False)
def ui_db_status():
    return {"connected": db is not None, "url": db.url if db else None, "error": db_error}


@app.get("/", include_in_schema=False)
def ui():
    return FileResponse(BASE / "static" / "index.html")


def _lan_ips() -> list[str]:
    import socket
    ips = set()
    try:  # the address used for outbound traffic = the main LAN IP
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("10.255.255.255", 1))
        ips.add(s.getsockname()[0])
        s.close()
    except OSError:
        pass
    return sorted(i for i in ips if not i.startswith("127."))


if __name__ == "__main__":
    import uvicorn
    host = os.getenv("HOST", "0.0.0.0")   # 0.0.0.0 = reachable from other machines via this PC's IP
    port = int(os.getenv("PORT", "8000"))
    print()
    print("  Amazon Product Scraper")
    print(f"  Local:    http://localhost:{port}/")
    if host == "0.0.0.0":
        for ip in _lan_ips():
            print(f"  Network:  http://{ip}:{port}/      API docs: http://{ip}:{port}/docs")
    print()
    uvicorn.run("app:app", host=host, port=port,
                workers=1,                      # jobs/cache live in memory: keep one process
                proxy_headers=True, forwarded_allow_ips="*")
