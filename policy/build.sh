#!/bin/zsh
# Builds policy/harborlight.rego into a wasm bundle and extracts policy.wasm.
# Expects ~/opt/opa (OPA v1.23.0+) on disk; falls back to $(which opa) if present.
set -euo pipefail
dir=${0:A:h}
repo=${dir:h}
opa=${OPA:-${HOME}/opt/opa}
[[ -x $opa ]] || opa=$(command -v opa) || { echo "opa not found; put it at ~/opt/opa or on PATH"; exit 1; }

build_dir=${BUILD_DIR:-$repo/build}
mkdir -p "$build_dir"

$opa check "$dir/harborlight.rego"
$opa build -t wasm -e harborlight/decision "$dir/harborlight.rego" -o "$build_dir/policy.tar.gz"
tar -xzf "$build_dir/policy.tar.gz" -C "$build_dir" -o
echo "Built $build_dir/policy.wasm  ($(wc -c < "$build_dir/policy.wasm") bytes)"
