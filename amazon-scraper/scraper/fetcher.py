"""Stealthy, concurrent HTTP fetcher for Amazon.

Anti-blocking techniques used:
  * Real browser TLS/HTTP2 fingerprints (curl_cffi impersonation) - the #1 reason
    plain `requests` gets blocked is its Python TLS fingerprint.
  * A pool of "identities" (browser profile + proxy + its own cookie jar) that are
    warmed up on the homepage like a real visitor and rotated per request.
  * Region-correct Accept-Language and realistic navigation headers / referers.
  * CAPTCHA / 503 / robot-check detection -> identity is burned and replaced, and
    the request is retried with exponential backoff + jitter.
  * Per-identity pacing (min delay between hits) and a global concurrency cap.
  * Optional rotating proxies (proxies.txt or PROXIES env), strongly recommended
    for large volumes - no tool can avoid blocks at scale from a single IP.
"""
from __future__ import annotations

import asyncio
import os
import random
import time
from dataclasses import dataclass, field
from pathlib import Path

from curl_cffi.requests import AsyncSession

from .regions import REGIONS

PROFILES = [
    "chrome131", "chrome133a", "chrome136", "chrome142", "chrome145", "chrome146",
    "edge101", "safari180", "safari184", "firefox144", "firefox147",
]

BLOCK_MARKERS = (
    "api-services-support@amazon.com",
    "/errors/validateCaptcha",
    "Type the characters you see in this image",
    "Enter the characters you see below",
    "To discuss automated access to Amazon data",
    "Sorry, we just need to make sure you're not a robot",
    "Click the button below to continue shopping",
)


ROOT = Path(__file__).resolve().parent.parent


def _read(path: Path) -> list[str]:
    if not path.exists():
        return []
    return [l.strip() for l in path.read_text().splitlines() if l.strip() and not l.startswith("#")]


def load_proxies(region: str | None = None) -> list[str | None]:
    """Region-specific proxies (proxies_<region>.txt or PROXIES_<REGION> env) win; otherwise
    the generic pool (proxies.txt or PROXIES env); otherwise direct connection.
    Amazon prices/stock follow the visitor's IP country, so for local prices on e.g.
    amazon.com use US proxies in proxies_us.txt."""
    if region:
        env = os.getenv(f"PROXIES_{region.upper()}", "")
        rp = [p.strip() for p in env.split(",") if p.strip()] + _read(ROOT / f"proxies_{region}.txt")
        if rp:
            return rp
    proxies = [p.strip() for p in os.getenv("PROXIES", "").split(",") if p.strip()]
    proxies += _read(Path(os.getenv("PROXY_FILE", ROOT / "proxies.txt")))
    return proxies or [None]


class BlockedError(Exception):
    pass


class NotFoundError(Exception):
    pass


@dataclass
class Identity:
    region: str
    profile: str
    proxy: str | None
    session: AsyncSession = field(repr=False)
    warmed: bool = False
    last_used: float = 0.0
    uses: int = 0
    busy: bool = False


class Fetcher:
    def __init__(self, pool_size: int = 8, max_concurrency: int = 16, min_delay: float = 1.0,
                 max_retries: int = 4, timeout: float = 20.0):
        self.pool_size = pool_size
        self.min_delay = min_delay
        self.max_retries = max_retries
        self.timeout = timeout
        self.proxies = load_proxies()
        self.sem = asyncio.Semaphore(max_concurrency)
        self.pools: dict[str, list[Identity]] = {}
        self.lock = asyncio.Lock()
        self.stats = {"requests": 0, "blocked": 0, "ok": 0, "not_found": 0}

    # ---------- identity management ----------
    def _new_identity(self, region: str) -> Identity:
        profile = random.choice(PROFILES)
        proxy = random.choice(load_proxies(region))
        sess = AsyncSession(
            impersonate=profile,
            proxy=proxy,
            timeout=self.timeout,
            allow_redirects=True,
        )
        return Identity(region=region, profile=profile, proxy=proxy, session=sess)

    async def _acquire(self, region: str) -> Identity:
        while True:
            async with self.lock:
                pool = self.pools.setdefault(region, [])
                while len(pool) < self.pool_size:
                    pool.append(self._new_identity(region))
                now = time.monotonic()
                free = [i for i in pool if not i.busy]
                if free:
                    ident = min(free, key=lambda i: i.last_used)
                    wait = self.min_delay - (now - ident.last_used)
                    ident.busy = True
                    break
            await asyncio.sleep(0.05)
        if wait > 0:
            await asyncio.sleep(wait + random.uniform(0, 0.4))
        return ident

    async def _release(self, ident: Identity, burned: bool = False):
        ident.last_used = time.monotonic()
        ident.uses += 1
        ident.busy = False
        if burned or ident.uses > random.randint(40, 80):
            async with self.lock:
                pool = self.pools.get(ident.region, [])
                if ident in pool:
                    pool.remove(ident)
            try:
                await ident.session.close()
            except Exception:
                pass

    def _headers(self, region: str, referer: str | None) -> dict:
        h = {
            "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8",
            "Accept-Language": REGIONS[region]["lang"],
            "Upgrade-Insecure-Requests": "1",
            "Sec-Fetch-Dest": "document",
            "Sec-Fetch-Mode": "navigate",
            "Sec-Fetch-Site": "same-origin" if referer else "none",
            "Sec-Fetch-User": "?1",
        }
        if referer:
            h["Referer"] = referer
        return h

    async def _warm(self, ident: Identity):
        """Visit the homepage first (like a real visitor) to pick up session cookies.
        Some regions answer with a 202 JS interstitial here; that is fine, product pages
        still load, so we just carry on."""
        if ident.warmed:
            return
        domain = REGIONS[ident.region]["domain"]
        try:
            r = await ident.session.get(f"https://{domain}/", headers=self._headers(ident.region, None))
            if self._is_blocked(r.status_code, r.text):
                raise BlockedError("blocked on warm-up")
        finally:
            ident.warmed = True
        await asyncio.sleep(random.uniform(0.2, 0.6))

    @staticmethod
    def _is_blocked(status: int, text: str) -> bool:
        if status in (503, 429, 403):
            return True
        head = text[:20000]
        return any(m in head for m in BLOCK_MARKERS)

    # ---------- public ----------
    async def get_product_html(self, asin: str, region: str) -> tuple[str, str]:
        domain = REGIONS[region]["domain"]
        url = f"https://{domain}/dp/{asin}?th=1&psc=1"
        last_err: Exception | None = None
        async with self.sem:
            for attempt in range(self.max_retries + 1):
                ident = await self._acquire(region)
                burned = False
                try:
                    await self._warm(ident)
                    self.stats["requests"] += 1
                    r = await ident.session.get(url, headers=self._headers(region, f"https://{domain}/"))
                    if r.status_code == 404:
                        self.stats["not_found"] += 1
                        raise NotFoundError(f"ASIN {asin} not found on {domain}")
                    if self._is_blocked(r.status_code, r.text):
                        self.stats["blocked"] += 1
                        raise BlockedError(f"blocked (HTTP {r.status_code}) via {ident.profile}")
                    if r.status_code >= 400:
                        raise BlockedError(f"HTTP {r.status_code}")
                    if r.status_code != 200 or ('id="productTitle"' not in r.text and 'id="title"' not in r.text):
                        # interstitial or truncated page -> new identity + retry
                        self.stats["blocked"] += 1
                        raise BlockedError(f"soft block (HTTP {r.status_code}, {len(r.text)} bytes)")
                    self.stats["ok"] += 1
                    return r.text, str(r.url)
                except NotFoundError:
                    raise
                except Exception as e:  # blocked, network error, proxy error...
                    burned = True
                    last_err = e
                finally:
                    await self._release(ident, burned=burned)
                # exponential backoff with jitter
                await asyncio.sleep(min(8, 0.7 * (2 ** attempt)) + random.uniform(0, 0.8))
        raise BlockedError(f"Failed after {self.max_retries + 1} attempts: {last_err}")

    async def close(self):
        for pool in self.pools.values():
            for i in pool:
                try:
                    await i.session.close()
                except Exception:
                    pass
        self.pools.clear()
