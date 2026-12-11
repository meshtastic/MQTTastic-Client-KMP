#!/usr/bin/env bash
# Stamps the release version into the Android sample: versionName as given, versionCode MAJOR*10000 + MINOR*100 + PATCH
# (a prerelease suffix such as -rc1 is left out of the code).
# release.yml runs it before building the sample; the committed module.yaml keeps placeholders.
#
#   scripts/stamp-sample.sh <MAJOR.MINOR.PATCH[-prerelease]>
set -euo pipefail

[ $# -eq 1 ] || { echo "usage: scripts/stamp-sample.sh <MAJOR.MINOR.PATCH[-prerelease]>" >&2; exit 2; }
version=$1
[[ "$version" =~ ^([0-9]+)\.([0-9]+)\.([0-9]+)(-[0-9A-Za-z.-]+)?$ ]] ||
  { echo "'$version' is not MAJOR.MINOR.PATCH[-prerelease]" >&2; exit 1; }
code=$((BASH_REMATCH[1] * 10000 + BASH_REMATCH[2] * 100 + BASH_REMATCH[3]))
[ "$code" -ge 1 ] || code=1

file=$(cd "$(dirname "$0")/.." && pwd)/sample/android-app/module.yaml
awk -v code="$code" -v name="$version" '
  /^    versionCode:/ { $0 = "    versionCode: " code; n++ }
  /^    versionName:/ { $0 = "    versionName: " name; n++ }
  1
  END { exit n != 2 }' "$file" > "$file.tmp" || { rm -f "$file.tmp"; echo "no versionCode and versionName in $file" >&2; exit 1; }
mv "$file.tmp" "$file"
echo "sample $version ($code)"
