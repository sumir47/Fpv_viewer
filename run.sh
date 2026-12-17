#!/usr/bin/env bash
# FPV Viewer - setup and start for Linux / macOS.
# First run creates a private Python environment next to this file and installs
# the packages into it. Extra arguments are passed through:  ./run.sh --check
set -e
cd "$(dirname "$0")"

if ! command -v python3 >/dev/null 2>&1; then
  echo "python3 was not found. Install Python 3.9 or newer and run this again." >&2
  exit 1
fi

if [ ! -x .venv/bin/python ]; then
  echo "Creating a private Python environment..."
  python3 -m venv .venv
fi

if [ ! -f .venv/.installed ]; then
  echo "Installing packages (first run only)..."
  .venv/bin/python -m pip install --upgrade pip >/dev/null 2>&1 || true
  .venv/bin/python -m pip install -r requirements.txt
  touch .venv/.installed
fi

exec .venv/bin/python fpv_viewer.py "$@"
