# Amazon Product Scraper

FastAPI service + web UI that scrapes Amazon product pages by ASIN for 22 marketplaces
(us, uk, ca, in, de, fr, it, es, nl, be, se, pl, tr, ie, jp, au, sg, ae, sa, eg, mx, br).

## Run

```powershell
pip install -r requirements.txt
python app.py
```

- UI: http://localhost:8000/ (Single ASIN, Bulk Excel upload, History tabs)
- API docs (Swagger): http://localhost:8000/docs

Or double-click `start.bat`.

### Access from other machines (by IP)

The server listens on all network interfaces (`HOST=0.0.0.0` in `.env`). At startup it
prints the address other machines should use, for example:

```
  Network:  http://192.168.10.189:8000/      API docs: http://192.168.10.189:8000/docs
```

- Other PCs and phones on the same network can open that URL. API clients use the same
  base URL, e.g. `http://192.168.10.189:8000/api/product/B082Y5FMQN?region=in`.
- Windows Firewall must allow inbound connections to Python on port 8000 (Windows asks
  the first time; on this PC it is already allowed).
- To change the port, set `PORT=` in `.env`. To make it reachable from this PC only, set `HOST=127.0.0.1`.
- The LAN IP can change if your router hands out a different one. Reserve a fixed IP
  for this PC in the router (DHCP reservation) so the URL stays the same.
- There is no login: anyone who can reach the IP can use the UI and the API.

## API

| Method | Path | Purpose |
|---|---|---|
| GET  | `/api/product/{asin}?region=us&fresh=false` | Scrape one ASIN (also accepts a product URL) |
| POST | `/api/bulk` `{"asins":[...],"region":"de","wait":false}` | Bulk scrape from JSON |
| POST | `/api/bulk/upload` (multipart: `file`, `region`) | Bulk scrape from .xlsx / .csv |
| GET  | `/api/jobs/{id}` | Job progress, answered immediately (HTTP 202 while running, 200 when done) |
| GET  | `/api/jobs/{id}?include_results=true` | Results. **Waits until the job finishes** (default timeout 600s) |
| GET  | `/api/jobs/{id}/download?format=xlsx\|json` | Download results (also waits until finished) |
| GET  | `/api/template` | Sample Excel template |
| GET  | `/api/regions`, `/api/stats` | Marketplaces / counters |

Bulk results always list **every** input ASIN, in input order, with `status`:
`ok`, `not_found`, `error`, or `pending` (only when you pass `wait=false`, or the
timeout runs out, while the job is still running).
Easiest for scripts: `POST /api/bulk` with `"wait": true` returns the finished results in one call.

Excel input: a column named `asin` (or `url`). If there is no header, every cell is scanned.
Duplicates are removed, and product URLs are converted to ASINs.

Fields returned: title, brand, price, list_price, discount, currency, rating, reviews_count,
availability, in_stock, seller, ships_from, best_sellers_rank, categories, main_image, images,
variation_asins, plus:

- `description`: the "About this item" bullets (also as a list in `about_this_item`)
- `features`: extra description content, i.e. "Product description" or the A+ "From the manufacturer/brand" text
- `details`: every Product Information attribute, e.g. `{"Brand": "BETOOLL", "Material": "Plastic", ...}`
- `detail_sections`: the same attributes grouped as on Amazon (Item details, Measurements, ...)

Excel export: the **Products** sheet has the fixed columns followed by one column per
attribute (Brand, Material, Item Weight, ...), with each value on the ASIN's row. The
**Detail Sections** sheet lists the same data as asin / section / attribute / value.

## Configuration (env vars)

| Var | Default | Meaning |
|---|---|---|
| `CONCURRENCY` | 16 | parallel requests |
| `POOL_SIZE` | 8 | browser identities per region |
| `MIN_DELAY` | 1.0 | seconds between hits per identity |
| `MAX_RETRIES` | 4 | retries per ASIN |
| `PROXIES` / `proxies.txt` | – | generic proxy pool, one `http://user:pass@host:port` per line |
| `PROXIES_US` / `proxies_us.txt` | – | proxies used only for that region |

## Important: prices follow your IP's country

Amazon prices and stock depend on the visitor's country. From an Indian IP, amazon.com
shows INR prices and "This item cannot be shipped to your selected delivery location".
For local prices in a marketplace, put proxies from that country in `proxies_<region>.txt`.

## Database (web UI only)

- Scrapes started from the **web UI** (single and bulk) are saved to a database. You can see
  them in the **History** tab, and their Excel downloads still work after a restart.
- Calls to the **REST API** (`/api/...`) are **never** saved. They stay in memory only.

Configure it in `.env` (see `.env.example`):

```
DATABASE_URL=mysql+pymysql://root:YOUR_PASSWORD@127.0.0.1:3306/amazon_scraper?charset=utf8mb4
```

If it is not set, a SQLite file `amazon_scraper.db` is used. Tables are created
automatically on startup; for MySQL, create the empty database first.

| Table | Contents |
|---|---|
| `scrape_jobs` | one row per UI run (single / bulk, region, file name, counts, timestamps) |
| `job_items` | each ASIN in a run, with status / error and a link to the product |
| `products` | one row per (asin, region): title, price, rating, description, features, ... |
| `attribute_definitions` | each distinct Product Information attribute name (Brand, Material, ...) |
| `product_attributes` | attribute values per product, plus the Amazon section they came from |
