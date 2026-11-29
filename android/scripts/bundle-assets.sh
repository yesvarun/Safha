#!/usr/bin/env bash
# Copies the web app (repo root) and pdf.js into src/main/assets for the APK.
set -euo pipefail
cd "$(dirname "$0")/.."
A=src/main/assets
rm -rf "$A"; mkdir -p "$A/pdfjs"
cp ../index.html ../manifest.webmanifest ../icon.svg ../icon-192.png ../icon-512.png "$A/"
PDFJS_VERSION=$(grep -o "pdfjs-dist@[0-9.]*" ../index.html | head -1 | cut -d@ -f2)
echo "pdf.js $PDFJS_VERSION"
TMP=$(mktemp -d)
(cd "$TMP" && npm pack "pdfjs-dist@$PDFJS_VERSION" --silent >/dev/null && tar xzf pdfjs-dist-*.tgz)
P="$TMP/package"
mkdir -p "$A/pdfjs/build"
# the "legacy" build of pdf.js carries polyfills, so it also runs on phones with an older Android WebView
B="$P/legacy/build"; [ -f "$B/pdf.min.mjs" ] || B="$P/build"
echo "using $B"
cp "$B/pdf.min.mjs" "$B/pdf.worker.min.mjs" "$A/pdfjs/build/"
for d in cmaps standard_fonts wasm iccs; do [ -d "$P/$d" ] && cp -r "$P/$d" "$A/pdfjs/"; done
rm -rf "$TMP"
du -sh "$A" "$A/pdfjs"
