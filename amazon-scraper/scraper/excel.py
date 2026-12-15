"""Read ASINs from Excel/CSV uploads and write results to Excel."""
from __future__ import annotations

import csv
import io

from openpyxl import Workbook, load_workbook
from openpyxl.cell.cell import ILLEGAL_CHARACTERS_RE
from openpyxl.styles import Font, PatternFill
from openpyxl.utils import get_column_letter

from .service import normalize_asin

# fixed columns; after these, every Product Information attribute (Brand, Material,
# Item Weight, ...) gets its own column, filled against each ASIN.
COLUMNS = ["asin", "region", "status", "title", "brand", "price", "list_price", "discount", "currency",
           "rating", "reviews_count", "availability", "in_stock", "seller", "ships_from",
           "best_sellers_rank", "categories", "description", "features", "main_image", "images",
           "variation_asins", "url", "error"]
SKIP_ATTRS = {"ASIN", "Customer Reviews", "Best Sellers Rank"}  # already fixed columns


def _cell(v):
    if isinstance(v, list):
        v = " | ".join(map(str, v))
    if isinstance(v, str):
        v = ILLEGAL_CHARACTERS_RE.sub("", v)[:32000]  # Excel cell limit is 32,767 chars
    return v


def read_asins(filename: str, content: bytes) -> tuple[list[str], list[str]]:
    """Returns (valid_unique_asins, invalid_values). Uses a column named 'asin' if present,
    otherwise scans every cell."""
    rows: list[list] = []
    if filename.lower().endswith((".csv", ".txt")):
        text = content.decode("utf-8-sig", errors="ignore")
        rows = [r for r in csv.reader(io.StringIO(text))]
    else:
        wb = load_workbook(io.BytesIO(content), read_only=True, data_only=True)
        for ws in wb.worksheets:
            rows += [list(r) for r in ws.iter_rows(values_only=True)]
    if not rows:
        return [], []

    header = [str(c).strip().lower() if c is not None else "" for c in rows[0]]
    col = next((i for i, h in enumerate(header) if h in ("asin", "asins", "product asin", "sku asin", "url", "link")), None)
    cells = [r[col] for r in rows[1:] if col < len(r)] if col is not None else [c for r in rows for c in r]

    seen, valid, invalid = set(), [], []
    for c in cells:
        if c is None or str(c).strip() == "":
            continue
        a = normalize_asin(c)
        if a:
            if a not in seen:
                seen.add(a)
                valid.append(a)
        elif col is not None:
            invalid.append(str(c))
    return valid, invalid


def results_to_xlsx(results: list[dict]) -> bytes:
    attrs: list[str] = []
    for r in results:
        for k in (r.get("details") or {}):
            if k not in attrs and k not in SKIP_ATTRS:
                attrs.append(k)

    wb = Workbook()
    ws = wb.active
    ws.title = "Products"
    ws.append(COLUMNS + attrs)
    for i, c in enumerate(ws[1]):
        c.font = Font(bold=True, color="FFFFFF")
        c.fill = PatternFill("solid", fgColor="232F3E" if i < len(COLUMNS) else "37475A")
    for r in results:
        d = r.get("details") or {}
        ws.append([_cell(r.get(k)) for k in COLUMNS] + [_cell(d.get(k)) for k in attrs])
    ws.freeze_panes = "B2"
    widths = {"asin": 13, "title": 50, "description": 60, "features": 60, "brand": 16, "url": 30}
    for i, name in enumerate(COLUMNS + attrs, start=1):
        ws.column_dimensions[get_column_letter(i)].width = widths.get(name, 18 if i > len(COLUMNS) else 11)

    # same attributes in Amazon's grouping: one row per (asin, section, attribute)
    ss = wb.create_sheet("Detail Sections")
    ss.append(["asin", "section", "attribute", "value"])
    for c in ss[1]:
        c.font = Font(bold=True)
    for r in results:
        for sec, kv in (r.get("detail_sections") or {}).items():
            for k, v in kv.items():
                ss.append([r.get("asin"), sec, k, _cell(v)])
    for col, w in zip("ABCD", [13, 22, 34, 80]):
        ss.column_dimensions[col].width = w

    buf = io.BytesIO()
    wb.save(buf)
    return buf.getvalue()


def template_xlsx() -> bytes:
    wb = Workbook()
    ws = wb.active
    ws.append(["asin"])
    for a in ["B0BSHF7WHW", "B09G9FPHY6", "B08N5WRWNW"]:
        ws.append([a])
    buf = io.BytesIO()
    wb.save(buf)
    return buf.getvalue()
