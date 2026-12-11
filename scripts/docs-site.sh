#!/usr/bin/env bash
# Assembles the API reference site from the per-module Dokka output: one directory per module and an index page.
#
#   ./kotlin do dokka && scripts/docs-site.sh [out-dir]   # default: build/site
set -euo pipefail

root="${DOCS_SITE_ROOT:-$(cd "$(dirname "$0")/.." && pwd)}"
out="${1:-$root/build/site}"
modules=(core transport-tcp transport-ws)

rm -rf "$out"
mkdir -p "$out"
{
  cat <<'HTML'
<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>MQTTastic Client API reference</title>
<style>body{font:16px/1.5 system-ui,sans-serif;max-width:40rem;margin:3rem auto;padding:0 1rem}code{font-size:.95em}</style>
</head>
<body>
<h1>MQTTastic Client API reference</h1>
<ul>
HTML
  for module in "${modules[@]}"; do
    [ -s "$root/build/dokka/$module/index.html" ] || {
      echo "docs-site: no Dokka output for $module under $root/build/dokka: run ./kotlin do dokka" >&2
      exit 1
    }
    cp -R "$root/build/dokka/$module" "$out/$module"
    printf '<li><a href="%s/"><code>mqtt-client-%s</code></a></li>\n' "$module" "$module"
  done
  printf '</ul>\n</body>\n</html>\n'
} > "$out/index.html"
echo "docs-site: $out"
