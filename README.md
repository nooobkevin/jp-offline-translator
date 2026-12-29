# JP Offline Translator

A personal offline Japanese translator for the vivo X200 Pro mini (Dimensity 9400, Android 15). Capture Japanese text with the in-app viewfinder, pick an image, or share one from another app. Bundled ML Kit reads the text, and Tencent Hy-MT3 translates it into English, Traditional Chinese, or Simplified Chinese.

Both **Text** and **Image** default to Simplified Chinese and remember their target separately. The **Text** screen also translates into Japanese. A request like `How do I say 'where is the station' politely in Japanese?` extracts the phrase and uses Tencent's polite-style translation prompt. This is a translator, not a general chatbot. Other inputs are treated as literal text to translate into the selected language.

## Build and install

Install JDK 21, the Android SDK and command-line tools, Android platform 35, build-tools 35.0.0, NDK 28.2.13676358, CMake 3.31.6, and a host C/C++ toolchain and Ninja available on `PATH`. Set `JAVA_HOME` and `ANDROID_HOME`.

```sh
git clone --recurse-submodules https://github.com/nooobkevin/jp-offline-translator.git
cd jp-offline-translator
git submodule update --init --recursive
sdkmanager "platforms;android-35" "build-tools;35.0.0" "ndk;28.2.13676358" "cmake;3.31.6"
./gradlew testHymtDebugUnitTest testLiteDebugUnitTest \
  :app:checkHymtDebugOfflineManifest :app:checkLiteDebugLiteManifest \
  lintHymtDebug lintLiteDebug assembleHymtDebug assembleLiteDebug
adb install -r app/build/outputs/apk/hymt/debug/app-hymt-debug.apk
adb install -r app/build/outputs/apk/lite/debug/app-lite-debug.apk
```

Both APKs target API 35 and run on API 29 or newer. The Hy-MT3 ARM build is specifically for ARMv8.6-A with dot product and i8mm, not older ARM phones. The x86_64 build is for emulator functional checks; **its token rates are not representative of the vivo phone**. The first build needs network access for dependencies. Hy-MT3 (`io.github.nooobkevin.jpoffline`) does not have the `INTERNET` permission. Its flavor manifest strips that permission from ML Kit's transport dependency. The build checks source and merged permissions for both flavors.

Both APKs retain `ACCESS_NETWORK_STATE` from ML Kit's datatransport dependency. Hy-MT3 can query connectivity, but cannot open its own network sockets without `INTERNET`. ML Kit OCR in both flavors and ML Kit Translation in Lite can use Play services `TelemetryLogging` IPC if Play services is present; the app permission does not govern that separate process.

The build enables `GGML_VULKAN=ON` for `arm64-v8a` and `x86_64`. CMake uses the pinned NDK's host `glslc` (shaderc) and fetches checksum-pinned Vulkan and SPIR-V headers. Only compiled shaders and backend code ship in the APK; the JNI library links to Android's system `libvulkan.so`.

## JP Offline Lite

Lite (`io.github.nooobkevin.jpoffline.lite`) installs alongside Hy-MT3 and does not ship llama.cpp or use a GGUF. It uses bundled Japanese OCR and Google ML Kit's on-device Japanese → Simplified Chinese or English translation. Lite declares `INTERNET` for explicit language-pack downloads, restricts trusted HTTPS domains for **in-app** HTTPS, and removes the SDK's CCT telemetry transport registration. ML Kit pack downloads use the system `DownloadManager`, which is outside the app's network security config, as is Play services IPC. Lite checks for installed packs and never initiates a download as part of translation.

Automatic translations in Lite are powered by [Google Translate](https://cloud.google.com/translate). See **Settings → Translation help** for the attribution and disclaimer.

For a Lite-only build, run `./gradlew testLiteDebugUnitTest lintLiteDebug assembleLiteDebug`. Only Hy-MT3 depends on the `:hymt-native` CMake build.

1. Select the target and tap **⋮ → 下載離線語言包** while online. Japanese is needed for either target; Simplified Chinese needs a second pack. Downloads are around 30 MB per model and vary by language. Wait for **已就緒**.
2. Turn off network access. Enable the camera and tap the round shutter, select a photo with the gallery button, or share an image to Lite. The result freezes the photo and replaces recognized text in place when packs are ready. **Original** switches back to the untouched photo without changing its zoom or pan. **Copy** and **Share** act on the full result; **Back** resumes the camera. The history icon opens the last result in this session.
3. Keep the same photo selected, tap **⋮ → Benchmark / 一鍵完整測試 → 一鍵完整測試**, then **Copy results TSV**. Engine `1` is ML Kit; targets `1` and `2` are Simplified Chinese and English. The numeric `trial` column uses `-1` for the real capture/pick and first overlay draw, `0` for the first run with a **new translator client**, and `1` and `2` for reuse of that client. Trial `0` does not reset the model or process caches. Photo benchmark rows repeat OCR on the already-decoded bitmap with `workers=4` and `workers=1`. Missing stages are `-1`. The <5 s and stretch targets are **unverified on vivo**.
4. Tap **系統翻譯探測** and **Copy probe TSV** to report Android's API 31+ system translation capabilities separately from ML Kit. No compatible system service is assumed.

Lite groups geometrically compatible Japanese OCR lines into paragraphs before translation. Horizontal sections read top to bottom and left to right within a row; vertical sections read right to left with each column read down. On frozen photos, Lite divides each translated paragraph across its original line boxes by source line length, preferring word and number boundaries. It covers each box with the median color from just outside its edges and fits contrasting text to the box's orientation; tall boxes display rotated text. Copy/Share preserves each full paragraph. Dense text, textured backgrounds, inconsistent OCR blocks and complex layouts can still fit imperfectly. In the photo TSV, `grouping_ms` is part of `ocr_to_translation_ms`; `row_mapping_ms` and `overlay_prep_ms` are part of `translation_to_draw_ms` when a draw is observed. ML Kit does not provide document context, a glossary, or a Traditional Chinese target; Japanese-to-Chinese uses an English pivot. OCR, not translation, determines how well vertical text and furigana are read. If a first photo arrives while pack status is still unknown, Lite waits at most five seconds for the status check or an existing pack operation; it never starts a download on the photo's behalf.

Cold-open timing requires granting camera permission first, then force-stopping Lite and reopening it. `open_to_preview_ms` starts at the initial Activity entry and survives rotation; `process_to_preview_ms` starts at Android's recorded process start. Both end when CameraX first reports a streaming preview and the shutter is enabled. Benchmark `total_ms` excludes drawing; `capture_to_draw_ms` is the measured end-to-end capture result.

Tap **Live: off** below the viewfinder to enable live overlays with installed packs. Live needs two matching observations before committing a changed scene, backs off for still scenes and severe thermal status, and pauses when the app stops or the camera freezes. The shutter still runs independent full-quality photo OCR. In **Benchmark**, cycle the analysis interval (450/550/700 ms) and tap **Copy live metrics TSV**. It reports delivered frames admitted/skipped, work and observation-window milliseconds, per-mille analyzer duty cycle, the last frame's stage times through overlay publication, and the number of cache misses. CameraX may itself drop extra frames before delivery; these are not counted. Live can be unavailable on cameras that cannot bind analysis alongside preview and still capture.

For host UI snapshots only, set `LITE_SCREEN_DIR` to an output folder containing a self-generated `synthetic-japanese.jpg`, then run `./gradlew testLiteDebugUnitTest --tests '*TranslateScreenSnapshotTest'`. Roborazzi renders the controls with a camera placeholder and mock translation. Leave `LITE_SCREEN_DIR` unset for APK builds.

## Load the model

Download the official [Hy-MT3-1.8B-Q4_K_M.gguf](https://huggingface.co/tencent/Hy-MT3-1.8B-GGUF), about 1.35 GB, onto your computer or phone. The model is [separately licensed under Apache-2.0](https://huggingface.co/tencent/Hy-MT3-1.8B-GGUF/blob/main/LICENSE.txt), is not in the APK, and is not redistributed here. A larger Q8_0 version exists but is not the default.

- **File picker:** Open the app and tap **Import GGUF**. The file is copied into app-private storage with progress; allow room for both copies. To replace it, use **Benchmark → Replace GGUF**.
- **ADB:** Launch the app once, then push the file to its external files directory. In the app tap **Check again**, or relaunch it. Use this exact basename; an imported private copy takes precedence over the external copy.

```sh
adb shell mkdir -p /sdcard/Android/data/io.github.nooobkevin.jpoffline/files
adb push Hy-MT3-1.8B-Q4_K_M.gguf /sdcard/Android/data/io.github.nooobkevin.jpoffline/files/Hy-MT3-1.8B-Q4_K_M.gguf
```

## Inference and benchmark

- Plain text uses the Chinese Default Translation and Style templates for Traditional and Simplified Chinese, and the English templates for other targets, from the [Tencent model card](https://huggingface.co/tencent/Hy-MT3-1.8B) and [GGUF README](https://huggingface.co/tencent/Hy-MT3-1.8B-GGUF). Plain text samples at temperature 0.7, top-p 0.6, top-k 20. The image overlay uses greedy decoding with language-specific instructions to make the output format more repeatable. Both use a repeat penalty of 1.05.
- A lower-priority worker streams updates up to ten times per second, with cancellation during loading and decoding. The model loads directly from the imported or external GGUF. It and its inference context stay resident when the app goes to the background, until a critical memory trim, process exit, backend change, or GGUF replacement. An active operation drains before native state is released. Long text splits at sentence or word boundaries when possible.
- **Benchmark** uses greedy decoding with a fixed prompt. **Reload & run** releases the model and context but does not clear Android's filesystem cache. The benchmark reports whether the output was nonempty, not the translated sentence.
- **CPU weight repack** on Benchmark defaults **On** (KleidiAI/CPU extra weight buffers). Turning it **Off** reloads the CPU model on the next run without extra buffers. Compare model load, mapped/repacked MiB, and RSS against prefill and decode throughput; plain weights may be slower to translate. No replacement GGUF is required.
- **Photo layout:** OCR filters adjacent-page edge fragments and combines wrapped lines in the same OCR block into a paragraph overlay. Headings, list items, prices, and times stay separate; number, time, and Latin-only rows are copied through.
- **Photo terminology:** Optionally place `image-terms.tsv` next to the sideloaded GGUF in the app's external files directory. Use one tab-separated `locale`, `source`, `translation` triple per line (`en`, `zh-Hans`, `zh-Hant`, or `ja`). Up to 24 rules for the current target are used; nonmatching rules are ignored. Terms are not written to metrics or benchmark exports.
- CPU settings start at four decode and four prefill threads, a 256-token microbatch, Flash Attention Auto and system scheduling. The resident worker pool sleeps while idle; turn it off to compare with the default llama.cpp scheduling path. The optional big-core setting uses the four highest-capacity CPUs only when Android exposes a clear top-four boundary and grants affinity. Higher thread counts can hurt performance on MT6991 ([llama.cpp #21763](https://github.com/ggml-org/llama.cpp/issues/21763)). GPU runs ignore CPU-only tuning.
- CPU is the default on every device. Vulkan is experimental and opt-in. The ARM GGML baseline compiles for ARMv8.6-A with SVE/SVE2 disabled ([llama.cpp #29884](https://github.com/ggml-org/llama.cpp/issues/29884)); separately built KleidiAI kernels are selected at runtime.
- Phrase extraction handles simple English requests, not arbitrary instructions or conversation.

### Compare CPU and Vulkan on the vivo

Select **CPU** or **GPU (experimental)** next to the backend status on **Text**, **Image**, or **Benchmark**. The picker is disabled during an operation or backend switch. An idle selection is saved, unloads the current backend, and reloads an installed model. The first launch after upgrading discards the old GPU preference; subsequent selections persist. If Vulkan fails to load, or the first uncancelled decode fails, the app falls back to CPU. A failed first decode is retried once, without showing its partial GPU output. The CPU fallback stays active until the user switches backends or reloads; errors after a successful Vulkan decode are reported without a retry. The backend label shows what actually ran and why a fallback occurred.

Android disables cooperative matrices before Vulkan initializes (`GGML_VK_DISABLE_COOPMAT=1` and `GGML_VK_DISABLE_COOPMAT2=1`) because of the Mali-G925 risk tracked in [llama.cpp #30006](https://github.com/ggml-org/llama.cpp/issues/30006). No OpenCL or NPU backend is included.

On the vivo X200 Pro mini (`V2419A`, Dimensity 9400, Immortalis-G925), use **Benchmark → Run comparison** and **Copy comparison** for one TSV. Check **Backend used** before comparing rates: a requested GPU run may actually use CPU. The 15 trials cover CPU decode/prefill threads **4/4** and **3/4**, each with system or requested big-core affinity, microbatch **256**, Flash Auto and the resident pool. GPU uses one default configuration without CPU tuning. Each configuration runs once with a model reload and twice warm. Cancel stops further trials and keeps completed rows; the app reloads the previous backend preference and leaves the manual CPU controls unchanged.

For a combined Image and CPU repack test, pick a photo with recognized text, then tap **一鍵完整測試** on **Image** or **Benchmark**. Both CPU repack-On flows start with an empty test-only cache, then reopen with that cache kept. The experimental reopen row overlaps full checksum verification with GGUF metadata parsing; the default still verifies synchronously. Check **Repack cache status**: a requested miss or hit can fail, and reload does not clear Android's filesystem cache. The test cache temporarily needs extra disk space but does not replace your normal packed weights.

The CPU image rows also cover resident prefix reuse, prefix reuse disabled, and experimental drafting on a first and repeat translation. The two GPU rows cover reload and warm. The short CPU benchmark runs repack Off before On using decode/prefill threads 3/4, big-core affinity, microbatch 256, Flash Auto, and the resident pool. Both metrics switches are temporarily enabled; the app restores your settings and reloads your backend when finished or cancelled. **Copy results** exports 24 rows with settings, counts, and timings only.

Drafting is tested only by the experimental CPU image rows. It proposes tokens found in the prompt or the last completed experimental request for the same tokenized prompt. The model verifies each guess before it is streamed, but batched evaluation can change a greedy choice at near-ties. The full-test rows are speed experiments, not guarantees of identical output. A first translation may not speed up, and pages that need multiple requests may not get repeat hits. The draft stays in memory; no output cache is written to disk. Normal image translation and the short benchmark keep drafting off. Native warm-mode values are 0 (normal), 1 (no prefix reuse), and 2 (draft); independent-line variants use a separate path.

The final seven CPU rows test independent line prompts sequentially, then in isolated batches of up to eight, with and without copying the fixed instruction KV. Two wider prefix-copy rows use up to 16 lines and a 512-token microbatch, comparing 3/4 decode/prefill threads with requested big-core affinity against 4/6 threads with system scheduling. The last two repeat OCR on the selected bitmap, with serial versus overlapping prefix prefill. Per-line batching and prefix-copy changed brand and product meaning on the public synthetic receipt. These paths remain full-test-only; whole-page (PAGE) translation stays the default. Compare the last two rows for OCR contention and frame misses; their wall includes OCR, unlike the other warm rows.

On eligible CPU repack-On loads, the app keeps reusable packed weights in app-private storage (allow roughly another model's worth of free space). The original GGUF is still required. The first eligible open after this update misses and rebuilds the old cache once because its key now hashes the architecture-specific repack sources. A compatible subsequent load checks the cached bytes and maps them without repacking. Invalid or unavailable caches fall back to normal loading. Use **Benchmark → Clear repack cache** only to reset your normal cache outside the full test, and check **Repack cache status** and read/write times rather than assuming a hit.

### Performance metrics

Turn on **Performance metrics** beneath the backend picker on any tab. The last translation or benchmark report stays available while the app is open. **Copy metrics** contains settings, timings and counts only; neither this report nor **Copy comparison** includes a prompt, OCR, translation, file path, or photo. The performance report and its copy button are hidden when the switch is off. The comparison remains available as a separate, explicitly requested operation.

The report distinguishes wall time and native first-token time, and resident runs from model reloads (which do not clear OS caches). Load time excludes the GPU context check; context setup time is shown separately. Process RSS is resident process memory, including resident shared pages; available system memory is Android's estimate of memory available system-wide. Neither is a GPU-memory measurement.

`畫面卡頓（錯過 N 幀）` measures this app's reported frames that missed their draw deadline.
計算翻譯期間畫面未能及時繪製的幀數，用來衡量卡頓。

**Detailed metrics**, also off by default, adds decode latency percentiles and the five slowest step indices, native phase timings (including explicit Vulkan synchronization waits), and before/after Android thermal status. Enable it before a translation or a comparison to collect those samples. This debug APK allows local shell profiling.

The Copy reports include `n_seq` (widest batch submitted; sequential is 1), `Copied prefix tokens` (sum of tokens assigned to additional sequences), and comma-separated `Prompt tokens per sequence` and `Generated tokens per sequence` in submission order. `Prepared prefix eval ms` measures the separately prepared fixed prefix; `OCR wall ms` and `First token ms (OCR-inclusive run)` apply to the OCR trials. `Prefill tok/s` counts newly evaluated tokens; `Decode tok/s` aggregates generated tokens across sequences. Effective decode throughput divides generated tokens by wall time. These fields contain counts, settings and timings only, not text or token IDs. For drafting and independent-line batches, a decode latency sample measures one target evaluation, which may handle multiple tokens.

Kevin's December 4, 2026 short-sentence baseline (`1ed8c77`): **CPU** 5,987–6,532 ms load, 82–138 prefill tokens/s and 20.3–24.7 decode tokens/s with four big cores; **GPU** 1,216.9 ms load, 88–130 prefill tokens/s and 141.2 then 102.8 decode tokens/s. These older timings are not photo timings. The current benchmark synchronizes GPU completions and needs fresh vivo measurements to assess the reported GPU jank and warm-run slowdown.

## Image overlay

On the **Image** tab, open **Camera** and select **Capture & translate**. The app asks for camera permission only when you open the viewfinder. It processes the still in memory and starts OCR and translation automatically if the GGUF is present. If camera access is denied or unavailable, use **Pick image** or share a photo, then tap **Translate**. Live OCR is not used.

The overlay replaces each recognized line as its translation finishes. **Original** and **Translation** keep the same pan and zoom. Zoom to read small text at fit scale. Tap a translated line to highlight it and open a sheet with both languages and **Copy translation**. The **Translated text** panel lists completed lines in reading order, with **Select all** and **Copy all**; it also includes text without usable overlay geometry.

ML Kit and the preview use the same upright, downsampled bitmap. The app clips line boxes to the image and trims intersecting boxes; text is sized from each box's image-space height and condensed horizontally when needed. The text, sampled border color, and image zoom together. Ink color follows the sampled background luminance. Line boxes are axis-aligned, so heavily skewed photos can be less precise.

The image translator numbers its rows and uses the model card's **Structured Data 2** prompt. It tries the whole photo in one request, splitting into large chunks only if the tokenizer finds the input plus output budget will not fit the 4,096-token context. It prioritizes the visible area and maps output IDs back to the original positions. Overlay rows appear after each batch is checked for split or duplicate rows. Only unaligned or invalid rows are retried; rows that cannot be verified keep the original text. It skips standalone numeric/price/ID/date/symbol rows, translates repeated text once, and restores trailing currency amounts verbatim. A small offline glossary helps with retail terms and brands. Check translations of names, addresses, and receipt labels against the original; line checks cannot detect every mistranslation.

The completion status reports line count and elapsed translation time; it does not include OCR. `adb logcat -s JPTranslator` records OCR and inference timings, load count, prefill/decode tokens and times, cached tokens, and fallback requests without logging recognized or translated text.

Editing the recognized text switches to plain-text translation because arbitrary edits cannot reliably be mapped back to image regions. Restore the original OCR text to re-enable the overlay.

## Host model smoke test

With the llama.cpp submodule checked out, install a host C/C++ toolchain, CMake 3.31 or newer, JDK 21, and `kotlinc` (Kotlin 2.x). Then run:

```sh
GGUF_PATH=/path/to/Hy-MT3-1.8B-Q4_K_M.gguf bash tools/host-smoke/run.sh
```

The smoke test compiles the app's `TranslationText.kt` directly and uses its native `Inference` implementation at four threads. It checks four sample translations, including that Japanese → Traditional Chinese produces Han with no kana. Outputs can vary with sampling; host tok/s are not vivo measurements. It also tests packed-cache policy and compares exact greedy token IDs after fresh repacking and a verified cache hit. Use a repack-capable host and leave room for the temporary packed weights. Set `HOST_SMOKE_BUILD_DIR` to reuse a native build directory across runs. If the GGUF path is unset or missing, the script skips before building anything, including in Android CI, which does not download the model.

The optional private image regression requires local Tesseract with `jpn` and `eng` models. Set `JP_FIXTURES_DIR` to a directory **outside** this repo, set `GGUF_PATH`, and run `./tools/host-smoke/run-regression.sh`. It skips when `JP_FIXTURES_DIR` is unset. Raw OCR stays in the sibling orchestration workspace's `evidence-overnight` or `evidence-round-c` directory, and the report contains only anonymized IDs and aggregate metrics. Host OCR is not Android ML Kit.

The regression accepts `JP_CPU_THREADS`, `JP_CPU_BATCH_THREADS`, `JP_CPU_MICROBATCH`, `JP_CPU_RESIDENT_POOL`, and `JP_CPU_FLASH_AUTO` to reproduce the Benchmark settings on the host. It cannot measure Android affinity or Arm kernels.

## NPU status

NPU is not pursued. The accompanying orchestration feasibility report (`evidence-feasibility/REPORT.md`, *Feasibility Report: Running `tencent/Hy-MT3-1.8B` on MediaTek Dimensity 9400 NPU vs `llama.cpp`*) identifies custom model export and MediaTek toolchain barriers. This app uses the report's CPU/KleidiAI recommendation; it does not claim vivo performance measurements.

## Upstream and licensing

App code is MIT. See [NOTICE.md](NOTICE.md) for the llama.cpp pin, Android example attribution, and third-party dependencies.
