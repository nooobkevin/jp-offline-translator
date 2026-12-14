#!/usr/bin/env bash
set -euo pipefail
umask 077
ulimit -c 0

if [[ -z "${JP_FIXTURES_DIR:-}" ]]; then
    echo "SKIP: JP_FIXTURES_DIR is unset."
    exit 0
fi

smoke_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
repo_dir="$(cd -- "$smoke_dir/../.." && pwd -P)"
orchestrate="$(realpath -m "$repo_dir/../hymt-android-orchestrate")"
output="$(realpath -m "${JP_EVIDENCE_DIR:-$orchestrate/evidence-overnight/a}")"
fixtures="$(realpath "$JP_FIXTURES_DIR")"
if [[ ( "$output" != "$orchestrate/evidence-overnight/"* && "$output" != "$orchestrate/evidence-round-c/"* &&
        "$output" != "$orchestrate/evidence-round-c-followup/"* && "$output" != "$orchestrate/evidence-round-e/"* ) ||
      "$fixtures" == "$repo_dir" || "$fixtures" == "$repo_dir/"* ||
      ! -f "${GGUF_PATH:-}" ]]; then
    echo "Use a private fixture directory outside the repo, offline evidence storage, and a local GGUF." >&2
    exit 2
fi
mkdir -p "$output/ocr"
if [[ -n "$(find "$output" -type l -print -quit)" ]]; then
    echo "Refusing an evidence directory containing symlinks." >&2
    exit 2
fi
work="$(mktemp -d "$output/.regression.XXXXXX")"
trap 'rm -rf -- "$work"' EXIT

count=0
while IFS= read -r -d '' image; do
    ((count += 1))
    printf -v id 'photo-%02d' "$count"
    cache="$output/ocr/$id.txt"
    hash="$(sha256sum < "$image" | cut -d ' ' -f1)"
    if [[ ! -s "$cache" || ! -f "$output/ocr/$id.sha256" ||
          "$(< "$output/ocr/$id.sha256")" != "$hash" || "${JP_REFRESH_OCR:-0}" == 1 ]]; then
        tesseract "$image" "$work/ocr" -l jpn+eng --psm 6 txt tsv 2> "$output/ocr/$id.stderr"
        mv -- "$work/ocr.txt" "$cache"
        mv -- "$work/ocr.tsv" "$output/ocr/$id.tsv"
        printf '%s\n' "$hash" > "$output/ocr/$id.sha256"
    fi
    printf '%s\n' "$cache" >> "$work/inputs.txt"
done < <(find "$fixtures" -maxdepth 1 -type f \( -iname '*.jpg' -o -iname '*.jpeg' \) -print0 | sort -z)
if (( count == 0 )); then
    echo "No fixture images found." >&2
    exit 2
fi

source_dir="$repo_dir/app/src/hymt/java/io/github/nooobkevin/jpoffline"
shared_dir="$repo_dir/app/src/main/java/io/github/nooobkevin/jpoffline"
kotlinc "$source_dir"/{ImageBatch,ImageTranslation,OcrLayout,ReceiptGlossary,TranslationText}.kt \
    "$shared_dir"/{OverlayGeometry,OcrLine}.kt \
    "$smoke_dir/Regression.kt" -include-runtime -d "$work/regression.jar"
build_dir="${HOST_SMOKE_BUILD_DIR:-$output/host-build}"
cmake -S "$smoke_dir" -B "$build_dir" -DCMAKE_BUILD_TYPE=Release > "$work/build.log" 2>&1 ||
    { cat "$work/build.log" >&2; exit 1; }
cmake --build "$build_dir" --target host-regression > "$work/build.log" 2>&1 ||
    { cat "$work/build.log" >&2; exit 1; }

receipt="$orchestrate/evidence-overlay-ux/receipt-ja.txt"
if [[ ! -f "$receipt" ]] ||
    [[ "$(sha256sum "$receipt" | cut -d ' ' -f1)" != d7fd4f0075be5a37ccefd9f3359f509137b1b28c9e95e8d74f9c169c584e4f2a ]]; then
    receipt="$work/no-public-receipt"
fi
mode="${JP_REGRESSION_MODE:-production}"
format=""
if [[ "$mode" == ab ]]; then
    report=ab.tsv
    mode=""
    limit="${JP_AB_PHOTOS:-3}"
    case "${JP_AB_FORMAT:-}" in
        Numbered|Delimiters|Structured)
            format="$JP_AB_FORMAT"
            report="ab-$format.tsv"
            ;;
        "") ;;
        *) echo "Invalid JP_AB_FORMAT." >&2; exit 2 ;;
    esac
else
    report=regression.tsv
    limit=""
fi
java "-XX:ErrorFile=$output/jvm-error-%p.log" -XX:-CreateCoredumpOnCrash -jar "$work/regression.jar" \
    "$build_dir/host-regression" "$GGUF_PATH" "$output/$report" "$receipt" "$work/inputs.txt" "$mode" "$limit" "$format"
echo "Wrote aggregate results to $output/$report."
