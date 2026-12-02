#!/bin/zsh
# Builds policy/harborlight.rego into a wasm bundle and extracts policy.wasm.
# Falls back to opa on PATH if ~/opt/opa is not present.
#
# On every build, also writes build/policy.wasm.sha256 as a manifest:
#   <wasm_sha256>  policy.wasm
#   <rego_sha256>  <rego_file>
# so a later invocation (or CI) can check wasm freshness against the rego
# inputs without re-shelling into opa.
#
# Flags:
#   --check   Exit non-zero if the wasm is missing or any .rego input is
#             newer than the wasm (no build, no network).
set -euo pipefail
dir=${0:A:h}
repo=${dir:h}
opa=${OPA:-${HOME}/opt/opa}
[[ -x $opa ]] || opa=$(command -v opa) || { echo "opa not found; put it at ~/opt/opa or on PATH"; exit 1; }

build_dir=${BUILD_DIR:-$repo/build}
wasm="$build_dir/policy.wasm"
manifest="$build_dir/policy.wasm.sha256"

mode=${1:-build}

# ---------- freshness check -------------------------------------------------
#
# True if any .rego under $dir is newer than the wasm, OR the wasm is missing,
# OR the manifest's rego sha does not match the current rego sha. On macOS
# zsh, use `stat -f %m` for mtime.
rego_files=("$dir"/*.rego(N))
wasm_fresh() {
    [[ -f $wasm && -f $manifest ]] || return 1
    # mtime guard
    local w_m r_m r
    w_m=$(stat -f %m "$wasm")
    for r in $rego_files; do
        r_m=$(stat -f %m "$r")
        (( r_m <= w_m )) || return 1
    done
    # content guard: manifest must record each current rego's current sha.
    for r in $rego_files; do
        local cur expected
        cur=$(shasum -a 256 "$r" | awk '{print $1}')
        expected=$(awk -v f="$(basename "$r")" '$2==f {print $1}' "$manifest")
        [[ -n $expected && $cur == $expected ]] || return 1
    done
    return 0
}

if [[ $mode == --check ]]; then
    if wasm_fresh; then
        echo "policy.wasm is fresh (manifest match for ${#rego_files[@]} .rego file(s))."
        exit 0
    fi
    echo "STALE: $wasm is missing or older than a .rego input. Run ./policy/build.sh." >&2
    exit 2
fi

# ---------- build -----------------------------------------------------------
mkdir -p "$build_dir"
$opa check "$dir"/*.rego
$opa build -t wasm -e harborlight/decision "$dir/harborlight.rego" -o "$build_dir/policy.tar.gz"
tar -xzf "$build_dir/policy.tar.gz" -C "$build_dir" -o
# OPA bundle tars carry Unix-epoch mtimes, which makes the extracted
# policy.wasm look permanently older than the .rego sources. Refresh its
# mtime so the --check guard is meaningful.
touch "$build_dir/policy.wasm"

# Write the sha256 manifest. Format mirrors `shasum -a 256` so `shasum -c`
# can verify the manifest line-for-line.
{
    (cd "$build_dir" && shasum -a 256 policy.wasm)
    for r in $rego_files; do
        (cd "$dir" && shasum -a 256 "$(basename "$r")")
    done
} > "$manifest"

echo "Built $wasm  ($(wc -c < "$wasm") bytes)"
echo "Wrote $manifest  ($(wc -l < "$manifest") lines)"
