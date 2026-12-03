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
cmake --build "$build_dir" --target host-smoke
java -Dfile.encoding=UTF-8 -jar "$work_dir/host-smoke.jar" "$build_dir/host-smoke" "$GGUF_PATH"
