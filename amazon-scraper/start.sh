#!/usr/bin/env bash
# Linux start script for the scraper. First time:
#   python3 -m venv .venv && .venv/bin/pip install -r requirements.txt
#   cp .env.example .env   # then edit DATABASE_URL, HOST, PORT
set -e
cd "$(dirname "$0")"
exec .venv/bin/python app.py
