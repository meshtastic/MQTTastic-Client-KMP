#!/usr/bin/env bash
# Decide whether CI's macOS and Windows test jobs run on a pull request, and print native=true or native=false (CI
# appends it to $GITHUB_OUTPUT).
#
#   scripts/ci-scope.sh <event> <base-sha>
#
# Those runners are the scarce ones and the merge queue tests the exact commit that lands, so a pull request skips the
# two jobs when every changed file is one they never read: docs, the changelog, a workflow other than ci.yml. Every
# other event runs them, and so does a base that cannot be diffed. Reads the changed files from git, so HEAD must be
# checked out and <base-sha> fetched.
set -euo pipefail

event="${1:?event}"
base="${2:-}"

# Files the macOS and Windows jobs never read. The lint job checks the changelog fragments on every run.
inert='^(docs/|changelog\.d/|\.github/|\.claude/|[^/]+\.md$|LICENSE$|\.gitignore$|renovate\.json$)'
gating='^(\.github/workflows/ci\.yml$|\.github/actions/|scripts/ci-scope\.sh$)'

emit() {
  echo "native=$1"
  echo "macOS and Windows jobs: run=$1 ($2)" >&2
  exit 0
}

[ "$event" = pull_request ] || emit true "$event"
if [ -z "$base" ] || ! git cat-file -e "$base^{commit}" 2>/dev/null; then
  emit true "no base to diff against"
fi
# --no-renames lists a moved file under both paths, so moving code into docs/ does not read as a docs change.
changed="$(git -c core.quotePath=false diff --name-only --no-renames "$base" HEAD)"
[ -n "$changed" ] || emit true "no changed files"

read_by_jobs="$(grep -Ev "$inert" <<<"$changed" || true)"
if [ -n "$read_by_jobs" ] || grep -Eq "$gating" <<<"$changed"; then
  emit true "the pull request changes files the jobs read"
fi
emit false "the merge queue runs it"
