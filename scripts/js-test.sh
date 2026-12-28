#!/usr/bin/env bash
# Runs the Kotlin/JS tests under Node. The Kotlin Toolchain links a module's js test executable but has no task
# that runs it.
#
#   scripts/js-test.sh [<module>...]    # default: core transport-ws
#
# kotlin-test reports through whatever `describe` and `it` it finds, so this hands it Node's built-in test runner.
# The npm packages the libraries import (`ws`) are the ones the Toolchain installs for the same module's wasmJs
# tests. Needs Node 20.6 or newer. A module that ran no test fails, so a link that silently drops the suite cannot
# pass.
set -euo pipefail

command -v node >/dev/null || { echo "$0 needs Node 20.6 or newer" >&2; exit 1; }
[ $# -gt 0 ] || set -- core transport-ws

root=$(cd "$(dirname "$0")/.." && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

cat > "$work/adapter.mjs" <<'ADAPTER'
import { describe, it } from 'node:test';

let tests = 0;
const counted = (fn) => (...args) => { tests++; return fn(...args); };
globalThis.describe = describe;
globalThis.xdescribe = describe.skip;
globalThis.it = counted(it);
globalThis.xit = counted(it.skip);
process.on('exit', (code) => {
  console.log(`js-test: ${tests} tests registered`);
  if (code === 0 && tests === 0) {
    console.error('js-test: no test ran');
    process.exitCode = 1;
  }
});
ADAPTER

status=0
for module in "$@"; do
  (cd "$root" && ./kotlin task ":$module:linkJsTest" && ./kotlin task ":$module:npmInstallWasmJsTest")
  out=$root/build/artifacts/CompiledWebArtifact/${module}jsTestrelease/kotlin-output
  packages=$root/build/tasks/_${module}_npmInstallWasmJsTest/node_modules
  entry=$(find "$out" -maxdepth 1 -name '*_test.mjs' 2>/dev/null | head -n 1 || true)
  [ -n "$entry" ] || { echo "js-test: no linked js test for $module under $out" >&2; exit 1; }
  # Node resolves a package from the importing file's directory upward, so the run gets its own tree.
  mkdir "$work/$module"
  cp -R "$out" "$work/$module/kotlin-output"
  if [ -d "$packages" ]; then ln -s "$packages" "$work/$module/node_modules"; fi
  echo "== $module (js, Node $(node --version))"
  node --import "$work/adapter.mjs" --test-reporter=spec "$work/$module/kotlin-output/$(basename "$entry")" || status=1
done
exit "$status"
