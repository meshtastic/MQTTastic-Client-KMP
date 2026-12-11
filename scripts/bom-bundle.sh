#!/usr/bin/env bash
# Builds the Maven Central bundle of org.meshtastic:mqtt-client-bom from the checked-in bom/pom.xml. The Kotlin Toolchain has
# no product type for a BOM, so release.yml passes the zip this writes to the kotlin-toolchain-publish action, which
# uploads and publishes it with the modules.
#
#   scripts/bom-bundle.sh <version> <output directory>
#
# Signs with the key in BOM_SIGNING_KEY, ASCII-armored or as the base64 between its armor lines (passphrase in BOM_SIGNING_KEY_PASSPHRASE, if it has one);
# without a key the bundle is unsigned, which is enough to check it but Central refuses it.
set -euo pipefail

[ $# -eq 2 ] || { echo "usage: scripts/bom-bundle.sh <version> <output directory>" >&2; exit 2; }
version=$1
mkdir -p "$2"
out=$(cd "$2" && pwd)
root=$(cd "$(dirname "$0")/.." && pwd)
pom=$root/bom/pom.xml

# The BOM pins itself and every module to one version; a stale one would pin consumers to the last release.
stale=$(grep -n '<version>' "$pom" | grep -vF "<version>$version</version>" || true)
[ -z "$stale" ] || { echo "bom/pom.xml is not all at $version:" >&2; echo "$stale" >&2; exit 1; }
for module in core transport-tcp transport-ws; do
  grep -qF "<artifactId>mqtt-client-$module</artifactId>" "$pom" || { echo "bom/pom.xml lacks mqtt-client-$module" >&2; exit 1; }
done

dir=$out/org/meshtastic/mqtt-client-bom/$version
rm -rf "$out/org/meshtastic/mqtt-client-bom"
mkdir -p "$dir"
file=$dir/mqtt-client-bom-$version.pom
cp "$pom" "$file"

sum() { if command -v "$1" >/dev/null; then "$1" "$3" | cut -d' ' -f1; else shasum -a "$2" "$3" | cut -d' ' -f1; fi; }
if command -v md5sum >/dev/null; then md5sum "$file" | cut -d' ' -f1 > "$file.md5"; else md5 -q "$file" > "$file.md5"; fi
sum sha1sum 1 "$file" > "$file.sha1"
sum sha256sum 256 "$file" > "$file.sha256"
sum sha512sum 512 "$file" > "$file.sha512"

if [ -n "${BOM_SIGNING_KEY:-}" ]; then
  GNUPGHOME=$(mktemp -d)
  export GNUPGHOME
  trap 'rm -rf "$GNUPGHOME"' EXIT
  # A key stored without its armor lines is decoded first; an armor checksum line (`=....`) is dropped.
  if grep -q -- '-----BEGIN PGP' <<<"$BOM_SIGNING_KEY"; then
    printf '%s\n' "$BOM_SIGNING_KEY" | gpg --batch --quiet --import
  else
    printf '%s\n' "$BOM_SIGNING_KEY" | sed '/^=/d' | tr -d ' \r\n' | base64 -d | gpg --batch --quiet --import
  fi
  gpg --batch --quiet --pinentry-mode loopback --passphrase "${BOM_SIGNING_KEY_PASSPHRASE:-}" --armor --detach-sign "$file"
else
  echo "BOM_SIGNING_KEY is not set: the bundle is unsigned" >&2
fi

bundle=$out/mqtt-client-bom-$version-central-bundle.zip
rm -f "$bundle"
(cd "$out" && zip -q -r "$bundle" "org/meshtastic/mqtt-client-bom/$version")
echo "$bundle"
