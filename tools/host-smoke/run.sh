#!/usr/bin/env bash
set -euo pipefail

if [[ ! -f "${GGUF_PATH:-}" ]]; then
    echo "SKIP: GGUF_PATH is unset or does not point to a GGUF file."
    exit 0
fi

smoke_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
repo_dir="$(cd -- "$smoke_dir/../.." && pwd)"
work_dir="$(mktemp -d)"
trap 'rm -rf -- "$work_dir"' EXIT

kotlinc \
    "$repo_dir/app/src/main/java/io/github/nooobkevin/jpoffline/TranslationText.kt" \
    "$smoke_dir/HostSmoke.kt" -include-runtime -d "$work_dir/host-smoke.jar"
build_dir="${HOST_SMOKE_BUILD_DIR:-$work_dir/native}"
cmake -S "$smoke_dir" -B "$build_dir" -DCMAKE_BUILD_TYPE=Release
cmake --build "$build_dir" --target host-smoke host-load-probe host-cache-policy
java -Dfile.encoding=UTF-8 -jar "$work_dir/host-smoke.jar" "$build_dir/host-smoke" "$GGUF_PATH"

mkdir "$work_dir/packed" "$work_dir/policy" "$work_dir/overlap-policy"
"$build_dir/host-cache-policy" "$work_dir/policy"
JP_PROBE_CACHE_OVERLAP=1 "$build_dir/host-cache-policy" "$work_dir/overlap-policy"
for expected in miss hit; do
    JP_PROBE_TOKEN_TRACE="$work_dir/$expected.ids" \
        "$build_dir/host-load-probe" "$GGUF_PATH" mmap repack short "$work_dir/packed" 2>"$work_dir/$expected.log" |
        tee "$work_dir/$expected.tsv"
    cat "$work_dir/$expected.log" >&2
    if [[ "$expected" == miss ]] &&
        grep -Eq '(^|[[:space:]])AMX[[:space:]]+model buffer size' "$work_dir/$expected.log" &&
        awk -F '\t' '$1 == "load" && $10 == "disabled" { found = 1 } END { exit !found }' "$work_dir/$expected.tsv"; then
        echo "SKIP: model is packed by AMX, which bypasses the packed-weight cache."
        exit 0
    fi
    awk -F '\t' -v expected="$expected" '$1 == "load" && $10 == expected { found = 1 } END { exit !found }' \
        "$work_dir/$expected.tsv" || { echo "FAIL: expected packed-weight cache $expected" >&2; exit 1; }
    test -s "$work_dir/$expected.ids"
done
cmp "$work_dir/miss.ids" "$work_dir/hit.ids"
JP_PROBE_CACHE_OVERLAP=1 JP_PROBE_TOKEN_TRACE="$work_dir/overlap.ids" \
    "$build_dir/host-load-probe" "$GGUF_PATH" mmap repack short "$work_dir/packed" 2>"$work_dir/overlap.log" |
    tee "$work_dir/overlap.tsv"
awk -F '\t' '$1 == "load" && $10 == "hit" { found = 1 } END { exit !found }' "$work_dir/overlap.tsv"
cmp "$work_dir/miss.ids" "$work_dir/overlap.ids"
echo "PASS: freshly repacked, synchronous-hit and overlap-hit weights produce identical greedy token IDs"
