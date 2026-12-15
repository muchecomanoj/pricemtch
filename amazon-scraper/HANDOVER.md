# Handover: Amazon scraper + PriceMatch backend/frontend

Three apps live in this folder:

| Folder | What | Runs on | Talks to |
|---|---|---|---|
| `/` (root) | **Amazon scraper**: Python FastAPI, its own web UI + API | port **8000** | Amazon; MySQL (UI history only) |
| `backend/` | **PriceMatch backend**: Spring Boot (Java 21) | 8080 local / 8083 live | PostgreSQL `price_intel`; the scraper (`GET /api/product/{asin}?region=..`) |
| `frontend/` | **PriceMatch frontend**: React + Vite | 5174 in dev; static files live | the backend only |

```
browser ─► frontend ─► backend ─► SP-API (US, CA)
                              └─► scraper :8000 ─► amazon.co.uk / .de / .in / ... (other 19 storefronts)
```

---

## 1. What was fixed

### Scraper (root folder)
1. **Bulk API returned results before the job finished.** A client that read `/api/jobs/{id}` too early saw most rows as missing (10 found vs 212 in the UI). Now `include_results=true` waits until the job is done (up to `timeout`, 600 s by default). It answers **202** while still running and **200** when done, and unfinished rows come back as `"status": "pending"` instead of disappearing. `POST /api/bulk?wait=true` and `/api/jobs/{id}/download` also wait.
2. **Prices in the wrong currency.** From India, amazon.co.uk shows rupees, and the scraper used to label them GBP. It now reports the real currency (`currency`), the storefront's currency (`marketplace_currency`) and `price_is_local`.
3. **Currency conversion.** When the price is foreign, it is converted at the day's rate (open.er-api.com, ECB as fallback, cached 12 h) and returned as `converted_price`, `converted_currency`, `fx_rate`, `price_note`, flagged as an estimate. Code: `scraper/fx.py`.
4. **UK proxy.** `proxies_uk.txt` routes **only amazon.co.uk** traffic through the PureVPN proxy (London), so UK pages show real £ prices. Products that showed "cannot be dispatched to your location" now have prices. Other storefronts connect directly.
5. **The web UI uses relative paths**, so it also works behind a reverse proxy under a sub-path such as `/amazon-scraper/`.
6. Earlier work: "About this item" goes into the `description` column and other product descriptions into `features`. Each Product Information attribute becomes its own Excel column. MySQL storage is used for the UI only; the API stores nothing. MySQL deadlocks were fixed, and the server can be reached on the LAN IP.

### Backend (`backend/`)
1. **The scraper client spoke the wrong protocol.** `AmazonScraperClient` was written for an old Chrome-based scraper (`POST /api/product` on port 5000) with different field names, so every non-US/CA lookup failed. It is rewritten for this scraper (`GET /api/product/{asin}?region=uk`) and translates the response into the shape the rest of the backend already reads. Nothing else in the backend changed.
2. **Only 5 storefronts were supported**; now there are 21 (GB, DE, FR, IT, ES, NL, SE, PL, BE, TR, AE, SA, EG, IN, JP, AU, SG, MX, BR, plus US/CA, which use SP-API first).
3. **Calls were serialised one at a time.** Up to `AMAZON_SCRAPER_MAX_CONCURRENT` (default 4) calls now run in parallel.
4. **Foreign-currency prices** are never stored as local. Converted prices arrive as `price_status=converted` and are shown with the "estimate" badge when `AMAZON_SCRAPER_ACCEPT_CONVERTED=true`.
5. Tests: `AmazonScraperClientTest` is new (8 tests) and `AmazonScraperFallbackTest` is updated; all 48 scraper tests pass. The 9 tests that need a live PostgreSQL fail only when the DB login is wrong.
6. New `run-backend-local.ps1`: loads every setting from `run-backend.ps1` and overrides only `FRONTEND_URL` and `AMAZON_SCRAPER_URL` for one machine.

### Frontend (`frontend/`)
1. The list of storefronts read by the scraper (`SCRAPED_REGIONS` in `src/utils/marketplaces.js`) grew from GB/DE/IN to all 19 non-US/CA storefronts.
2. Wording: "about 20 seconds" became "a few seconds"; "prices are estimates" became "a price may be missing when Amazon shows another currency".

---

## 2. Giving the folder to a colleague (Windows PC)

### Must change before or after copying
| File | Why |
|---|---|
| `proxies_uk.txt` | Contains the **PureVPN username and password**. Either remove it before sharing or tell the colleague it is personal. Without it, UK prices come back in rupees (converted estimates) or not at all. |
| `backend/run-backend.ps1` | Contains **live secrets** (Stripe, OpenAI, mail, eBay). Share it only with people allowed to hold them. |
| `.env` (root) | Scraper's MySQL login (`root`, blank password). Adjust on the colleague's PC. |
| `backend/run-backend.ps1` → `AMAZON_SCRAPER_URL` | Points at **this PC** (`http://192.168.10.189:8000`). On the colleague's PC use `http://localhost:8000` if they run the scraper themselves. |
| `backend/run-backend.ps1` → `FRONTEND_URL` | Must be the colleague's own frontend address (it is used in emails and Stripe links). |

### Setup on the colleague's PC
1. **Scraper:** Python 3.10+, then:
   ```powershell
   cd <folder>; pip install -r requirements.txt; copy .env.example .env
   ```
   Edit `.env` (MySQL URL, or leave `DATABASE_URL` empty to use SQLite), then run `python app.py` (or `start.bat`). The web UI is at http://localhost:8000/.
2. **Backend:** Java 21 and PostgreSQL with database `price_intel` and role `price_admin` (password as in `application.properties` or `SPRING_DATASOURCE_PASSWORD`). Build once with `mvnw.cmd package -DskipTests`, then run `powershell -ExecutionPolicy Bypass -File backend\run-backend-local.ps1`.
3. **Frontend:** Node **18+** (Node 14 is too old). Run `cd frontend; npm ci; npm run dev:local` → http://localhost:5174/pricematch-react/
   - `npm run dev` (shared mode) points at the backend on `192.168.11.83`; `dev:local` points at `localhost:8080`.
4. **UK proxy:** sign the PureVPN Chrome extension in to "United Kingdom", open `chrome://net-internals/#proxy`, and base64-decode the PAC script to find the server (e.g. `px023005.routetouse.com:10798`). Then put this in `proxies_uk.txt`:
   ```
   https://<vpn-username>:<vpn-password>@<server>:10798
   ```
   Restart the scraper. Check: `http://localhost:8000/api/product/B0058O8PUU?region=uk` should show a £ price.

### Things that differ between machines
- The scraper keeps bulk jobs and its 30-minute cache **in memory**; a restart loses running jobs (the UI's history survives in MySQL).
- The scraper has **no login**. With `HOST=0.0.0.0` anyone on the LAN can use it. Use `HOST=127.0.0.1` when only the local backend needs it.

---

## 3. Deploying to the live Linux server

The current live setup (from `frontend/.env.production` and `backend/docker-compose.yml`):
- frontend at `http://88.208.224.110/pricematch-react/`, calling `http://88.208.224.110/pricematch-api/api/v1`
- backend in Docker (`backend-pricematch`, port 8083, env from `backend/.env`)
- old scraper at `http://88.208.224.110/amazon-scraper`

> ⚠️ **The new backend does not work with the old scraper on the server.** Deploy the new scraper **before or together with** the backend, or UK/EU/IN lookups will fail.

### 3.1 Scraper (Python)
```bash
cd /opt/amazon-scraper            # copy the root folder here, without backend/ and frontend/
python3 -m venv .venv && .venv/bin/pip install -r requirements.txt
cp .env.example .env              # set DATABASE_URL (MySQL or leave SQLite), HOST, PORT
chmod +x start.sh
```
Set `HOST=127.0.0.1` in `.env`. Nginx or the backend container reaches it locally; **do not expose port 8000 publicly**, since it has no login.

systemd unit `/etc/systemd/system/amazon-scraper.service`:
```ini
[Unit]
Description=Amazon scraper
After=network.target mysql.service

[Service]
WorkingDirectory=/opt/amazon-scraper
ExecStart=/opt/amazon-scraper/start.sh
Restart=always
User=www-data

[Install]
WantedBy=multi-user.target
```
```bash
sudo systemctl daemon-reload && sudo systemctl enable --now amazon-scraper
curl -s localhost:8000/api/regions | head -c 100
```
Keep **one worker** (already set in `app.py`): jobs and cache are in-process memory.

Optional nginx sub-path (replaces the old `/amazon-scraper`):
```nginx
location /amazon-scraper/ {
    proxy_pass http://127.0.0.1:8000/;      # trailing slash strips the prefix
    proxy_read_timeout 900s;                # bulk ?wait=true can take minutes
    client_max_body_size 20m;               # Excel uploads
    # add auth_basic here if it must be reachable from outside
}
```

**Proxies on the server:** a server in a datacentre is usually seen by Amazon as its own country (e.g. UK if the server is in the UK) and is blocked more often than a home IP. Check `curl -s ipinfo.io/country` on the server. For every storefront that is **not** that country, add `proxies_<region>.txt`. The PureVPN extension server changes from time to time; a paid static proxy is more reliable for a server.

### 3.2 Backend (Docker, as now)
```bash
cd backend && ./mvnw -q package -DskipTests       # or build on a dev PC and copy target/*.jar
# There is no Dockerfile in this folder: the image `backend-pricematch:latest` is built on the
# server with whatever recipe was used before. Rebuild it with the new jar, then:
docker compose up -d
```
Add or check these in `backend/.env` on the server:
```
AMAZON_SCRAPER_ENABLED=true
AMAZON_SCRAPER_URL=http://host.docker.internal:8000      # scraper on the same host
AMAZON_SCRAPER_MAX_CONCURRENT=4
AMAZON_SCRAPER_ACCEPT_CONVERTED=true                      # show converted prices as estimates
FRONTEND_URL=http://88.208.224.110/pricematch-react      # real public URL, no trailing slash
```
- `host.docker.internal` works because `docker-compose.yml` already maps it. In that case the scraper must listen on an address the container can reach: set `HOST=0.0.0.0` and **block port 8000 in the firewall** (`ufw deny 8000`), or point the URL at the nginx path (`http://88.208.224.110/amazon-scraper`).
- **Database:** Flyway runs migrations automatically on start. The live DB is at schema version **27** while this code ships up to **26**. Make sure the server's code is not older than the DB (pull the latest backend code before deploying).
- Never copy `run-backend.ps1` to the server; the server uses `backend/.env`.

### 3.3 Frontend
```bash
cd frontend && npm ci && npm run build       # uses .env.production → /pricematch-api/api/v1
```
Copy `dist/` to the folder nginx serves at `/pricematch-react/` (Vite `base` is `/pricematch-react/`, so the path must match). For client-side routes:
```nginx
location /pricematch-react/ {
    alias /var/www/pricematch-react/;
    try_files $uri $uri/ /pricematch-react/index.html;
}
```

### 3.4 Order and check
1. Scraper → `curl localhost:8000/api/product/B082Y5FMQN?region=in` returns `"status":"ok"`.
2. Backend → container logs show `Started BackendApplication` and no Flyway error.
3. Frontend → log in, run a single UK ASIN search, then a small bulk file.

### 3.5 Never commit
`.env`, `proxies*.txt`, `backend/run-backend*.ps1`, `backend/.env`. These are covered by the `.gitignore` files in the root and `backend/`.
