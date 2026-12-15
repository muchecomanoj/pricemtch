@echo off
REM Starts the Amazon scraper so it is reachable at http://<this-PC-IP>:8000/
REM Settings come from .env (HOST, PORT, DATABASE_URL, ...).
cd /d "%~dp0"
python app.py
pause
