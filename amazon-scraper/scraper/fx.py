"""Daily exchange rates, for prices Amazon quoted in a foreign currency.

Amazon prices by the visitor's location, so amazon.co.uk opened from India shows
rupees. Those are converted to the storefront's currency and flagged as an
estimate: the foreign quote includes import duty and international shipping, so
it reads higher than what a local shopper pays. Real local prices need a proxy
in that country (proxies_<region>.txt).

Rates are fetched at most every 12 hours and kept in memory. A failed fetch
leaves the price unconverted rather than guessing.
"""
from __future__ import annotations

import json
import logging
import threading
import time
import urllib.request

log = logging.getLogger("scraper.fx")

TTL = 12 * 3600
SOURCES = [
    # (name, url template, json path to the rates dict)
    ("open.er-api.com", "https://open.er-api.com/v6/latest/{base}", "rates"),
    ("frankfurter (ECB)", "https://api.frankfurter.dev/v1/latest?base={base}", "rates"),
]

_cache: dict[str, tuple[float, dict, str]] = {}  # base -> (fetched_at, rates, source)
_lock = threading.Lock()


def _fetch(base: str) -> tuple[dict, str] | None:
    for name, url, key in SOURCES:
        try:
            req = urllib.request.Request(url.format(base=base), headers={"User-Agent": "fx-client/1.0"})
            with urllib.request.urlopen(req, timeout=10) as r:
                rates = json.load(r).get(key) or {}
            if rates:
                return {k.upper(): float(v) for k, v in rates.items()}, name
        except Exception as e:  # try the next source
            log.warning("FX source %s failed for %s: %s", name, base, e)
    return None


def rate(from_ccy: str, to_ccy: str) -> tuple[float, str] | None:
    """(rate, source) such that amount_in_from * rate = amount_in_to, or None."""
    f, t = (from_ccy or "").upper(), (to_ccy or "").upper()
    if not f or not t:
        return None
    if f == t:
        return 1.0, "identity"
    with _lock:
        hit = _cache.get(f)
        if not hit or time.time() - hit[0] > TTL:
            got = _fetch(f)
            if got:
                hit = (time.time(), got[0], got[1])
                _cache[f] = hit
        if not hit or t not in hit[1]:
            return None
        return hit[1][t], hit[2]


def convert_result(data: dict) -> dict:
    """Adds converted_* fields when the price is in a foreign currency. Mutates and returns data."""
    price, cur, market = data.get("price"), data.get("currency"), data.get("marketplace_currency")
    if price is None or not cur or not market or cur == market or data.get("price_is_local") is not False:
        return data
    got = rate(cur, market)
    if not got:
        data["price_note"] = f"Price shown in {cur}; no {cur}->{market} rate available to convert it."
        return data
    r, source = got
    data.update(
        converted_price=round(float(price) * r, 2),
        converted_currency=market,
        fx_rate=round(r, 8),
        fx_source=source,
        price_estimated=True,
        price_note=(f"Estimate: Amazon showed {data.get('price_text') or price} because the reader is "
                    f"outside the country; converted to {market} at {r:.6g} ({source}). Includes import "
                    f"duty and shipping, so it is usually above the local shelf price."),
    )
    return data
