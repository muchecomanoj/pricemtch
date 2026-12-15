"""Parse an Amazon product page (any marketplace) into a flat dict."""
from __future__ import annotations

import json
import re

from selectolax.lexbor import LexborHTMLParser as HTMLParser


def _t(node) -> str | None:
    if node is None:
        return None
    s = re.sub(r"\s+", " ", node.text(separator=" ")).strip()
    return s or None


def _first(tree: HTMLParser, selectors: list[str]) -> str | None:
    for sel in selectors:
        v = _t(tree.css_first(sel))
        if v:
            return v
    return None


def parse_number(s: str | None) -> float | None:
    """Handles 1,234.56 / 1.234,56 / 1 234,56 / ₹1,23,456 etc."""
    if not s:
        return None
    s = re.sub(r"[^\d.,]", "", s)
    if not s:
        return None
    if "," in s and "." in s:
        if s.rfind(",") > s.rfind("."):
            s = s.replace(".", "").replace(",", ".")
        else:
            s = s.replace(",", "")
    elif "," in s:
        parts = s.split(",")
        s = s.replace(",", ".") if len(parts[-1]) in (1, 2) else s.replace(",", "")
    elif s.count(".") > 1:
        s = s.replace(".", "")
    elif "." in s and len(s.split(".")[-1]) == 3:
        s = s.replace(".", "")  # 1.234 (thousands sep in EU)
    try:
        return float(s)
    except ValueError:
        return None


def parse_int(s: str | None) -> int | None:
    if not s:
        return None
    d = re.sub(r"[^\d]", "", s)
    return int(d) if d else None


# Currency shown in a price string. Amazon prices by the visitor's IP, so e.g. amazon.co.uk
# opened from India shows "INR 5,114.19" - the marketplace's currency (GBP) would be wrong.
_CODE_RE = re.compile(r"(?<![A-Z])(USD|CAD|GBP|EUR|INR|JPY|AUD|MXN|BRL|SEK|PLN|TRY|AED|SAR|EGP|SGD|CHF|CNY)(?![A-Z])")
_SYMBOLS = [("US$", "USD"), ("CA$", "CAD"), ("C$", "CAD"), ("A$", "AUD"), ("AU$", "AUD"), ("S$", "SGD"),
            ("MX$", "MXN"), ("R$", "BRL"), ("₹", "INR"), ("£", "GBP"), ("€", "EUR"), ("¥", "JPY"),
            ("￥", "JPY"), ("zł", "PLN"), ("₺", "TRY"), ("TL", "TRY"), ("kr", "SEK")]
_DOLLAR_MARKETS = {"USD", "CAD", "AUD", "MXN", "SGD"}


def detect_currency(price_text: str | None, marketplace_currency: str) -> str | None:
    if not price_text:
        return None
    m = _CODE_RE.search(price_text.upper())
    if m:
        return m.group(1)
    for sym, code in _SYMBOLS:
        if sym in price_text:
            return code
    if "$" in price_text:  # bare "$": the marketplace's own dollar
        return marketplace_currency if marketplace_currency in _DOLLAR_MARKETS else None
    return None


def parse_product(html: str, asin: str, region: str, url: str, currency: str) -> dict:
    tree = HTMLParser(html)
    # capture JS-embedded data before stripping scripts
    desc_noscript = _t(tree.css_first("#bookDescription_feature_div noscript"))
    tree.strip_tags(["script", "style"])

    title = _first(tree, ["#productTitle", "#title", "h1#title span"])

    # ---- price ----
    price_str = None
    # Only look inside the buy box: generic ".a-price" also matches prices of OTHER products
    # in carousels. Build from whole + fraction because Amazon sometimes renders an empty
    # decimal span, so the .a-offscreen text loses its decimal point ("INR5,11419").
    for scope in ("#corePriceDisplay_desktop_feature_div .priceToPay", "#corePrice_feature_div .a-price",
                  "#apex_desktop .priceToPay", "#apex_desktop .a-price", "#apex_offerDisplay_desktop .a-price",
                  "#buybox .a-price", "#desktop_buybox .a-price"):
        whole = _t(tree.css_first(f"{scope} .a-price-whole"))
        if whole:
            sym = _t(tree.css_first(f"{scope} .a-price-symbol")) or ""
            frac = _t(tree.css_first(f"{scope} .a-price-fraction"))
            whole = re.sub(r"[^\d]", "", whole)
            price_str = f"{sym}{whole}" + (f".{frac}" if frac else "")
            break
    price_str = price_str or _first(tree, [
        "#corePriceDisplay_desktop_feature_div .priceToPay .a-offscreen",
        "#corePriceDisplay_desktop_feature_div .a-price .a-offscreen",
        "#corePrice_feature_div .a-price .a-offscreen",
        "#apex_desktop .a-price .a-offscreen",
        "#priceblock_ourprice", "#priceblock_dealprice", "#priceblock_saleprice",
        "#price_inside_buybox", "#newBuyBoxPrice", "#kindle-price", "#price",
    ])
    list_price_str = _first(tree, [
        "#corePriceDisplay_desktop_feature_div .basisPrice .a-offscreen",
        "#corePriceDisplay_desktop_feature_div span.a-price.a-text-price .a-offscreen",
        "#corePrice_desktop .a-text-price .a-offscreen",
        "#listPrice", "#priceblock_listprice",
    ])
    discount = _first(tree, ["#corePriceDisplay_desktop_feature_div .savingsPercentage",
                              "#apex_desktop .savingsPercentage"])

    # ---- rating / reviews ----
    rating_str = _first(tree, ["#acrPopover .a-icon-alt", "#averageCustomerReviews .a-icon-alt",
                                "span[data-hook=rating-out-of-text]"])
    rating = None
    if rating_str:
        m = re.search(r"(\d+[.,]\d+|\d+)", rating_str)
        rating = parse_number(m.group(1).replace(",", ".")) if m else None
    reviews = parse_int(_first(tree, ["#acrCustomerReviewText", "#acrCustomerReviewLink span"]))

    # ---- availability / seller ----
    availability = _first(tree, ["#availability span", "#availability", "#outOfStock .a-color-price"])
    seller = _first(tree, ["#sellerProfileTriggerId", "#merchant-info a span", "#merchantInfoFeature_feature_div .offer-display-feature-text-message",
                           "#merchant-info"])
    ships_from = _first(tree, ["#fulfillerInfoFeature_feature_div .offer-display-feature-text-message",
                               "[tabular-attribute-name='Ships from'] .tabular-buybox-text"])
    brand = _first(tree, ["#bylineInfo", "#brand", "tr.po-brand td.a-span9 span"])
    if brand:
        brand = re.sub(r"^(Visit the|Brand:|Marke:|Marque\s*:|Marca:|Besuche den|Visita lo Store di)\s*", "", brand, flags=re.I)
        brand = re.sub(r"\s*(Store|-Store|Shop)$", "", brand).strip()

    # ---- content ----
    # "About this item" - Amazon uses several layouts depending on category / page version
    bullets: list[str] = []
    for sel in ("#feature-bullets ul li span.a-list-item",
                "#productFactsDesktopExpander ul li span.a-list-item",
                "#nic-po-expander-content ul li span.a-list-item",
                "#featurebullets_feature_div ul li span.a-list-item",
                "#bookDescription_feature_div ul li"):
        bullets = [b for b in (_t(li) for li in tree.css(sel)) if b and not b.lower().startswith("see more product details")]
        if bullets:
            break
    bullets = list(dict.fromkeys(bullets))
    # Extra description content (goes to the "features" field): the classic
    # "Product description" block, book blurb, or the A+ "From the manufacturer/brand" content.
    product_description = _first(tree, ["#productDescription"]) or desc_noscript         or _first(tree, ["#bookDescription_feature_div"])
    if not product_description:
        parts = []
        for sel in ("#aplus_feature_div #aplus", "#aplus", "#aplus_feature_div", "#aplusBrandStory_feature_div"):
            n = tree.css_first(sel)
            txt = _t(n)
            if txt:
                txt = re.sub(r"^(Product description|From the manufacturer|From the brand)\s*", "", txt, flags=re.I)
                if txt and len(txt) > 20 and txt not in parts:
                    parts.append(txt)
                    if sel != "#aplusBrandStory_feature_div":
                        break  # main A+ found; brand story is only a fallback
        product_description = " ".join(parts) or None
    breadcrumbs = [_t(a) for a in tree.css("#wayfinding-breadcrumbs_feature_div ul li a")]
    breadcrumbs = [b for b in breadcrumbs if b]

    # ---- images ----
    images: list[str] = []
    m = re.search(r"'colorImages':\s*\{\s*'initial':\s*(\[.*?\])\s*\}", html, re.S)
    if m:
        try:
            for img in json.loads(m.group(1)):
                u = img.get("hiRes") or img.get("large")
                if u:
                    images.append(u)
        except Exception:
            pass
    if not images:
        main = tree.css_first("#landingImage") or tree.css_first("#imgBlkFront") or tree.css_first("#main-image")
        if main:
            dyn = main.attributes.get("data-a-dynamic-image")
            if dyn:
                try:
                    images = list(json.loads(dyn).keys())
                except Exception:
                    pass
            if not images and main.attributes.get("src"):
                images = [main.attributes["src"]]

    # ---- details ----
    # detail_sections keeps Amazon's grouping ("Item details", "Audio", "Battery", ...);
    # details is the same data flattened into one dict.
    sections: dict[str, dict[str, str]] = {}

    def clean(x: str | None) -> str:
        return (x or "").strip(" :‎‏	")

    def add(section: str, k: str | None, v: str | None):
        k, v = clean(k), clean(v)
        if k and v and k != v and not v.startswith("Would you like to"):
            sections.setdefault(section, {}).setdefault(k, v)

    # top "product overview" table (Brand, Color, Form factor, ...)
    for row in tree.css("#productOverview_feature_div table tr, #poExpander table tr"):
        tds = row.css("td")
        if len(tds) >= 2:
            add("Overview", _t(tds[0]), _t(tds[-1]))

    # new collapsible "Product information" layout
    for cont in tree.css("#prodDetails .a-expander-container, #productDetails_expanderSectionTables .a-expander-container"):
        head = clean(_t(cont.css_first(".a-expander-prompt")) or _t(cont.css_first(".a-expander-header"))) or "Product information"
        if head.lower() == "feedback":
            continue
        for row in cont.css("table tr"):
            add(head, _t(row.css_first("th")), _t(row.css_first("td")))

    # warranty & support (free text, not a table of pairs)
    # (the text sits in invalid markup inside a <table>, so read the whole wrapper)
    w = tree.css_first("#productSpecifications_dp_warranty_and_support") or         tree.css_first("#productDetails_warranty_support_sections")
    if w:
        txt = _t(w)
        if txt:
            sections.setdefault("Warranty & Support", {})["Warranty & Support"] = re.sub(r"^Warranty & Support\s*", "", txt)

    # classic layouts: tech-spec / additional-information tables
    for sel, name in (("#productDetails_techSpec_section_1", "Technical Details"),
                      ("#productDetails_techSpec_section_2", "Technical Details"),
                      ("#technicalSpecifications_section_1", "Technical Details"),
                      ("#productDetails_detailBullets_sections1", "Additional Information"),
                      ("#productDetails_db_sections", "Additional Information")):
        for row in tree.css(f"{sel} tr"):
            add(name, _t(row.css_first("th")), _t(row.css_first("td")))
    # remaining prodDetTable tables not inside an expander
    for tbl in tree.css("#prodDetails table.prodDetTable"):
        for row in tbl.css("tr"):
            k = clean(_t(row.css_first("th")))
            if k and not any(k in sec for sec in sections.values()):
                add("Product information", k, _t(row.css_first("td")))

    # bullet-list layout (books, media, many EU/IN pages)
    for li in tree.css("#detailBullets_feature_div li, #detailBulletsWrapper_feature_div #detailBullets_feature_div li"):
        k = _t(li.css_first("span.a-text-bold"))
        if k:
            full = _t(li) or ""
            add("Product details", k, full.replace(k, "", 1))
    rank_li = tree.css_first("#detailBulletsWrapper_feature_div ul.detail-bullet-list > li span.a-text-bold")
    if rank_li and "rank" in (rank_li.text() or "").lower():
        add("Product details", _t(rank_li), (_t(rank_li.parent) or "").replace(_t(rank_li) or "", "", 1))

    for sec in sections.values():
        if "Customer Reviews" in sec:
            m = re.search(r"(\d+(?:[.,]\d+)?) out of 5 stars.*?\(([\d,.]+)\)", sec["Customer Reviews"])
            if m:
                sec["Customer Reviews"] = f"{m.group(1)} out of 5 stars ({m.group(2)})"

    details: dict[str, str] = {}
    for sec in sections.values():
        for k, v in sec.items():
            details.setdefault(k, v)

    bsr = None
    for k, v in details.items():
        if re.search(r"best\s*sellers?\s*rank|bestseller|meilleures ventes|más vendidos|più venduti|売れ筋", k, re.I):
            bsr = v
            break
    if not bsr:
        bsr = _t(tree.css_first("#SalesRank"))

    variations: list[str] = []
    m = re.search(r'"dimensionToAsinMap"\s*:\s*\{([^}]*)\}', html)
    if m:
        variations = sorted(set(re.findall(r'"([A-Z0-9]{10})"', m.group(1))))

    return {
        "asin": asin,
        "region": region,
        "url": url,
        "title": title,
        "brand": brand,
        "price": parse_number(price_str),
        "price_text": price_str,
        "list_price": parse_number(list_price_str),
        "discount": discount,
        # currency = what the price is actually quoted in; marketplace_currency = the store's own.
        # price_is_local is False when Amazon showed a foreign-currency price (geo-IP), so the
        # amount is not the local shelf price.
        "currency": (detected := detect_currency(price_str, currency)) or currency,
        "marketplace_currency": currency,
        "price_is_local": None if not price_str else
            (detected == currency if detected else "$" not in price_str),
        "rating": rating,
        "reviews_count": reviews,
        "availability": availability,
        "in_stock": bool(availability) and not re.search(
            r"unavailable|out of stock|nicht verfügbar|indisponible|no disponible|non disponibile|在庫切れ|currently unavailable",
            availability or "", re.I),
        "seller": seller,
        "ships_from": ships_from,
        "best_sellers_rank": bsr,
        "categories": breadcrumbs,
        # "About this item" bullets -> description; extra description content -> features
        "description": "\n".join(f"• {b}" for b in bullets) or None,
        "about_this_item": bullets,
        "features": product_description,
        "main_image": images[0] if images else None,
        "images": images,
        "variation_asins": [v for v in variations if v != asin],
        "details": details,
        "detail_sections": sections,
    }
