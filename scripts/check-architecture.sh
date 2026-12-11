#!/usr/bin/env bash
# Architecture rules no compiler or linter sees. Run from anywhere; CI runs it on every push.
#
#   ADR-0006  core depends on no other module of this project (its JVM tests may use //transport-tcp).
#   layout    no Gradle-era source directory (src/commonMain, src/jvmTest, ...), which the Toolchain would not compile.
set -euo pipefail
cd "$(dirname "$0")/.."

fail=0
report() { echo "::error::$*"; fail=1; }

# module.yaml and every template it applies, transitively. `//x` is a path from the repo root.
build_files() {
  local file=$1 applied
  [ -f "$file" ] || { echo "::error::$file is missing" >&2; exit 1; }
  echo "$file"
  awk '/^apply:/ { on = 1; next } /^[^ #-]/ { on = 0 } on && /^[[:space:]]*-/ { sub(/^[[:space:]]*-[[:space:]]*/, ""); print }' "$file" |
    while IFS= read -r applied; do
      case $applied in
        //*) build_files "${applied#//}" ;;
        *) build_files "$(dirname "$file")/$applied" ;;
      esac
    done
}

# ADR-0006: a module reference under any `dependencies` key of core, qualified or not, in block or flow style and
# quoted or bare. `test-dependencies` is allowed.
files=$(build_files core/module.yaml)
while IFS= read -r file; do
  found=$(awk -v quotes="[\"']?" '
    { line = $0; sub(/(^|[[:space:]])#.*/, "", line) }
    /^[^ #-]/ { on = (line ~ /^dependencies(@[^:]*)?:/) }
    on && line ~ ("(^[[:space:]]*-|[\\[,])[[:space:]]*" quotes "(//|\\.\\.?/)") { print FILENAME ":" FNR ": " $0 }
  ' "$file")
  [ -z "$found" ] || report "ADR-0006: core must not depend on another module of this project:"$'\n'"$found"
done <<< "$files"

# Layout: sources live in src, src@<platform>, test and test@<platform>.
stale=$(find . -type d \( -path ./build -o -path ./.git -o -path ./.claude -o -name node_modules \) -prune -o \
  -type d -path '*/src/*' \( -name '*Main' -o -name '*Test' -o -name main -o -name test \) -print)
[ -z "$stale" ] || report "Gradle-layout source directories the Toolchain does not compile:"$'\n'"$stale"

[ "$fail" = 0 ] && echo "architecture rules hold (ADR-0006, layout)"
exit "$fail"
