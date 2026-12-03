# JP Offline Translator

A personal offline Japanese translator for the vivo X200 Pro mini (Dimensity 9400, Android 15). Capture Japanese text with the in-app viewfinder, pick an image, or share one from another app. Bundled ML Kit reads the text, and Tencent Hy-MT3 translates it into English, Traditional Chinese, or Simplified Chinese.

Both **Text** and **Image** default to Simplified Chinese and remember their target separately. The **Text** screen also translates into Japanese. A request like `How do I say 'where is the station' politely in Japanese?` extracts the phrase and uses Tencent's polite-style translation prompt. This is a translator, not a general chatbot. Other inputs are treated as literal text to translate into the selected language.

## Build and install

Install JDK 21, the Android SDK and command-line tools, Android platform 35, build-tools 35.0.0, NDK 28.2.13676358, CMake 3.31.6, and a host C/C++ toolchain and Ninja available on `PATH`. Set `JAVA_HOME` and `ANDROID_HOME`.

```sh
git clone --recurse-submodules https://github.com/nooobkevin/jp-offline-translator.git
cd jp-offline-translator
git switch feat/offline-translator-baseline
git submodule update --init --recursive
sdkmanager "platforms;android-35" "build-tools;35.0.0" "ndk;28.2.13676358" "cmake;3.31.6"
./gradlew testDebugUnitTest :app:checkDebugOfflineManifest assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The debug APK targets API 35 and runs on API 29 or newer. The ARM build is specifically for ARMv8.6-A with dot product and i8mm, not older ARM phones. The x86_64 build is for emulator functional checks; **its token rates are not representative of the vivo phone**. The first build needs network access for dependencies. The installed app does not have the `INTERNET` permission. The build rejects declarations in app source and merged manifests; a removal directive strips the permission contributed by ML Kit's transport dependency.

The APK retains `ACCESS_NETWORK_STATE` from ML Kit's datatransport dependency to avoid risking runtime failures in that dependency without an OCR runtime test. It allows querying connectivity state, not opening network sockets without `INTERNET`.

The build enables `GGML_VULKAN=ON` for `arm64-v8a` and `x86_64`. CMake uses the pinned NDK's host `glslc` (shaderc) and fetches checksum-pinned Vulkan and SPIR-V headers. Only compiled shaders and backend code ship in the APK; the JNI library links to Android's system `libvulkan.so`.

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
- A background worker streams output and supports cancellation during loading and decoding. The model and its 2,048-token context stay resident between operations until Android requests a memory trim, the backend changes, or the GGUF is replaced. A memory trim waits for an active operation to finish before releasing native state. Long text splits at sentence or word boundaries when possible.
- **Benchmark** reports model load and context setup separately, prefill and decode throughput, backend, and the settings actually used. **Reload & run** releases the resident model and context first, but does not clear Android's filesystem cache. **Copy results** includes timing and the translated sentence.
- CPU settings start at four decode and four prefill threads, a 256-token microbatch, Flash Attention Auto and system scheduling. The resident worker pool sleeps while idle; turn it off to compare with the default llama.cpp scheduling path. The optional big-core setting uses the four highest-capacity CPUs only when Android exposes a clear top-four boundary and grants affinity. Higher thread counts can hurt performance on MT6991 ([llama.cpp #21763](https://github.com/ggml-org/llama.cpp/issues/21763)). GPU runs ignore CPU-only tuning.
- CPU is the default on every device. Vulkan is experimental and opt-in. The ARM GGML baseline compiles for ARMv8.6-A with SVE/SVE2 disabled ([llama.cpp #29884](https://github.com/ggml-org/llama.cpp/issues/29884)); separately built KleidiAI kernels are selected at runtime.
- Phrase extraction handles simple English requests, not arbitrary instructions or conversation.

### Compare CPU and Vulkan on the vivo

In **Benchmark → Preferred backend**, select **CPU** or **GPU (experimental)**. The app saves the choice, and the next translation or benchmark reloads the model if the choice changed. No app restart is needed. If Vulkan finds no usable GPU or fails to initialize or load the model/context, the app automatically loads on CPU. The backend label and the benchmark's **Backend** line show what ran: the Vulkan device name on success, or CPU with the Vulkan failure reason on fallback.

Android disables cooperative matrices before Vulkan initializes (`GGML_VK_DISABLE_COOPMAT=1` and `GGML_VK_DISABLE_COOPMAT2=1`) because of the Mali-G925 risk tracked in [llama.cpp #30006](https://github.com/ggml-org/llama.cpp/issues/30006). No OpenCL or NPU backend is included.

On the vivo X200 Pro mini (`V2419A`, Dimensity 9400, Immortalis-G925), run **Benchmark** with four threads first on **CPU**, then on **GPU**. Verify that the second result actually says **GPU / Vulkan**, and use **Copy results** to capture both runs. Compare model load time, prefill, and decode; the load metric excludes the GPU context check, and repeated loads can benefit from the file cache.

Kevin's December 3, 2026 Vulkan-build benchmark on this phone: **GPU** 1,168.4 ms load, 66.67 prefill tokens/s, 139.55 decode tokens/s; **CPU** 6,933.2 ms load, 124.03 prefill tokens/s, 21.89 decode tokens/s. This short sentence does not represent image translation: GPU made the phone less responsive and did not give a meaningful end-to-end speedup in subsequent use.

## Image overlay

On the **Image** tab, open **Camera** and select **Capture & translate**. The app asks for camera permission only when you open the viewfinder. It processes the still in memory and starts OCR and translation automatically if the GGUF is present. If camera access is denied or unavailable, use **Pick image** or share a photo, then tap **Translate**. Live OCR is not used.

The overlay replaces each recognized line as its translation finishes. **Original** and **Translation** keep the same pan and zoom. Zoom to read small text at fit scale. Tap a translated line to highlight it and open a sheet with both languages and **Copy translation**. The **Translated text** panel lists completed lines in reading order, with **Select all** and **Copy all**; it also includes text without usable overlay geometry.

ML Kit and the preview use the same upright, downsampled bitmap. The app clips line boxes to the image and trims intersecting boxes; text is sized from each box's image-space height and condensed horizontally when needed. The text, sampled border color, and image zoom together. Ink color follows the sampled background luminance. Line boxes are axis-aligned, so heavily skewed photos can be less precise.

The image translator sends bounded batches with every source line numbered, plus nearby OCR lines as context where available. It prioritizes the part of the image in the preview when you tap **Translate**, and shows each completed line at its original position. A batch with invalid numbering, a wrong line count, or truncated output is retried in isolation. If numbering is intact, only lines with changed numbers are retried. It reuses shared instruction tokens from the KV cache when possible, skips standalone numeric/price/ID/date/symbol rows, and translates repeated text only once. A small offline glossary supplies guidance for recognized retail terms and brands; trailing currency amounts are restored verbatim. Check translations of names, addresses, and receipt labels against the original; line checks cannot detect every mistranslation.

The completion status reports line count and elapsed translation time; it does not include OCR. `adb logcat -s JPTranslator` records OCR and inference timings, load count, prefill/decode tokens and times, cached tokens, and fallback requests without logging recognized or translated text.

Editing the recognized text switches to plain-text translation because arbitrary edits cannot reliably be mapped back to image regions. Restore the original OCR text to re-enable the overlay.

## Host model smoke test

With the llama.cpp submodule checked out, install a host C/C++ toolchain, CMake 3.31 or newer, JDK 21, and `kotlinc` (Kotlin 2.x). Then run:

```sh
GGUF_PATH=/path/to/Hy-MT3-1.8B-Q4_K_M.gguf bash tools/host-smoke/run.sh
```

The smoke test compiles the app's `TranslationText.kt` directly and uses its native `Inference` implementation at four threads. It checks four sample translations, including that Japanese → Traditional Chinese produces Han with no kana. Outputs can vary with sampling; host tok/s are not vivo measurements. Set `HOST_SMOKE_BUILD_DIR` to reuse a native build directory across runs. If the GGUF path is unset or missing, the script skips before building anything. Android CI runs unit tests and the offline manifest check without downloading a model.

The optional private image regression requires local Tesseract with `jpn` and `eng` models. Set `JP_FIXTURES_DIR` to a directory **outside** this repo, set `GGUF_PATH`, and run `./tools/host-smoke/run-regression.sh`. It skips when `JP_FIXTURES_DIR` is unset. Raw OCR stays in the sibling orchestration workspace's `evidence-overnight` directory, and the report contains only anonymized IDs and aggregate metrics. Host OCR is not Android ML Kit.

The regression accepts `JP_CPU_THREADS`, `JP_CPU_BATCH_THREADS`, `JP_CPU_MICROBATCH`, `JP_CPU_RESIDENT_POOL`, and `JP_CPU_FLASH_AUTO` to reproduce the Benchmark settings on the host. It cannot measure Android affinity or Arm kernels.

## NPU status

NPU is not pursued. The accompanying orchestration feasibility report (`evidence-feasibility/REPORT.md`, *Feasibility Report: Running `tencent/Hy-MT3-1.8B` on MediaTek Dimensity 9400 NPU vs `llama.cpp`*) identifies custom model export and MediaTek toolchain barriers. This app uses the report's CPU/KleidiAI recommendation; it does not claim vivo performance measurements.

## Upstream and licensing

App code is MIT. See [NOTICE.md](NOTICE.md) for the llama.cpp pin, Android example attribution, and third-party dependencies.
