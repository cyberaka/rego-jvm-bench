#!/bin/zsh
# A-side determinism guard:
# Export decisions from go-baseline twice, once with a different GOMAXPROCS,
# and confirm the outputs are byte-identical. If anything in the policy or
# generators drifts into non-determinism (goroutine ordering, map iteration
# leaking into output, real-clock cases depending on scheduling) this catches
# it before the disagreement check against B runs.
set -euo pipefail

cd ${0:A:h:h}

bin=./go-baseline/bin/go-baseline
[[ -x $bin ]] || { echo "build go-baseline first (go build -o bin/go-baseline ./go-baseline)"; exit 2; }

out1=./build/decisions.A.run1.jsonl
out2=./build/decisions.A.run2.jsonl
mkdir -p ./build

echo "run 1 (GOMAXPROCS=default)"
$bin export -out $out1
run1_lines=$(wc -l < $out1 | tr -d ' ')

echo "run 2 (GOMAXPROCS=1)"
GOMAXPROCS=1 $bin export -out $out2
run2_lines=$(wc -l < $out2 | tr -d ' ')

echo "lines: run1=$run1_lines run2=$run2_lines"
if ! diff -q $out1 $out2 >/dev/null; then
  echo "FAIL — outputs differ:"
  diff -u $out1 $out2 | head -40
  exit 1
fi

sha1=$(shasum -a 256 $out1 | awk '{print $1}')
sha2=$(shasum -a 256 $out2 | awk '{print $1}')
echo "sha256 run1=$sha1"
echo "sha256 run2=$sha2"
[[ $sha1 == $sha2 ]] && echo "OK — A exports are byte-identical across runs." \
  || { echo "FAIL — sha256 differ"; exit 1; }
