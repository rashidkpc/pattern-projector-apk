#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

if [[ ! -x node_modules/.bin/next ]]; then
  echo "Install web dependencies first (npm ci)" >&2
  exit 1
fi
if ! command -v rsync >/dev/null 2>&1; then
  echo "rsync is required to refresh the bundled static site" >&2
  exit 1
fi

./node_modules/.bin/next build
rsync -a --delete --exclude=/demo.gif out/ android-app/assets/www/
echo "Updated android-app/assets/www from the static export (demo.gif omitted)"
