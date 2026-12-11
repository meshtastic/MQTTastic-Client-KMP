#!/usr/bin/env bash
# Fails when line coverage of the published libraries, merged over their Kover reports, is under the bound. The bound
# is on the merged figure so a thinly unit-tested transport module need not clear it alone.
#
#   ./kotlin do koverReport && scripts/coverage-gate.sh [minimum percent]   # default: 80
set -euo pipefail
cd "$(dirname "$0")/.."

min=${1:-80}
reports=()
for module in core transport-tcp transport-ws; do
  report=build/kover/$module.xml
  [ -s "$report" ] || { echo "::error::no Kover report at $report: run ./kotlin do koverReport after the JVM tests"; exit 1; }
  reports+=("$report")
done

# The report-level LINE counter is the last direct child of <report>, after every package.
python3 - "$min" "${reports[@]}" <<'EOF'
import sys
import xml.etree.ElementTree as ET

minimum = float(sys.argv[1])
missed = covered = 0
for path in sys.argv[2:]:
    counter = ET.parse(path).getroot().find("counter[@type='LINE']")
    if counter is None:
        sys.exit(f"::error::{path} has no report-level LINE counter")
    m, c = int(counter.get("missed")), int(counter.get("covered"))
    print(f"{path}: {100 * c / (m + c):.2f}% of {m + c} lines")
    missed += m
    covered += c
percent = 100 * covered / (missed + covered)
print(f"merged: {percent:.2f}% of {missed + covered} lines (minimum {minimum:g}%)")
if percent < minimum:
    sys.exit(f"::error::merged line coverage {percent:.2f}% is under {minimum:g}%")
EOF
