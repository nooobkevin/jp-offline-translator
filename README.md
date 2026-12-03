# JP Offline Translator

A personal offline Japanese translator for the vivo X200 Pro mini (Dimensity 9400, Android 15). Pick an image, take a photo using the system camera, or share an image from another app. Edit the Japanese text recognized by bundled ML Kit, then translate it with Tencent Hy-MT3 into English, Traditional Chinese, or Simplified Chinese.

The **Text** screen also translates into Japanese. A request like `How do I say 'where is the station' politely in Japanese?` extracts the phrase and uses Tencent's polite-style translation prompt. This is a translator, not a general chatbot. Other inputs are treated as literal text to translate into the selected language.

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

- Uses the Chinese Default Translation and Style templates for Traditional and Simplified Chinese, and the English templates for other targets, from the [Tencent model card](https://huggingface.co/tencent/Hy-MT3-1.8B) and [GGUF README](https://huggingface.co/tencent/Hy-MT3-1.8B-GGUF). Each prompt uses a single user message and no system prompt. Temperature 0.7, top-p 0.6, top-k 20, repeat penalty 1.05.
- A background worker streams output and supports cancellation during loading and decoding. It keeps the model loaded and creates a fresh 2,048-token context per paragraph or chunk. Long paragraphs split at sentence or word boundaries when possible, and the app warns when generation reaches its output limit.
- **Benchmark** reloads the model and reports load time (which may benefit from the OS file cache), prefill and decode throughput, device, backend, and thread count. **Copy results** copies these values and the translated sentence. The default is four threads because higher counts can hurt performance on MT6991 ([llama.cpp #21763](https://github.com/ggml-org/llama.cpp/issues/21763)).
- CPU is the default. The ARM CPU path retains its fixed ARMv8.6-A KleidiAI configuration with SVE and SVE2 disabled ([llama.cpp #29884](https://github.com/ggml-org/llama.cpp/issues/29884)).
- Phrase extraction handles simple English requests, not arbitrary instructions or conversation.

### Compare CPU and Vulkan on the vivo

In **Benchmark → Preferred backend**, select **CPU** or **GPU**. The app saves the choice, and the next translation or benchmark reloads the model if the choice changed. No app restart is needed. If Vulkan finds no usable GPU or fails to initialize or load the model/context, the app automatically loads on CPU. **Loaded backend** and the benchmark's **Backend** line show what actually ran: the Vulkan device name on success, or CPU with the Vulkan failure reason on fallback.

Android disables cooperative matrices before Vulkan initializes (`GGML_VK_DISABLE_COOPMAT=1` and `GGML_VK_DISABLE_COOPMAT2=1`) because of the Mali-G925 risk tracked in [llama.cpp #30006](https://github.com/ggml-org/llama.cpp/issues/30006). No OpenCL or NPU backend is included.

On the vivo X200 Pro mini (`V2419A`, Dimensity 9400, Immortalis-G925), run **Benchmark** with four threads first on **CPU**, then on **GPU**. Verify that the second result actually says **GPU / Vulkan**, and use **Copy results** to capture both runs. Compare model load time, prefill, and decode; the load metric excludes the GPU context check, and repeated loads can benefit from the file cache.

Kevin's CPU reference from December 3, 2026 at 16:51 JST (four threads): **5,618.4 ms load, 142.13 tokens/s prefill, 24.69 tokens/s decode**. GPU performance on this phone has not been measured. Emulator or host GPU results are not vivo evidence.

## Image overlay

Tap **Translate** on the Image tab to replace each recognized region as its translation finishes. Switch between **Original** and **Translation** without losing the current zoom or pan. Pinch to zoom and drag to pan when zoomed. Small regions may need zooming before there is room for readable text. The selectable **Plain-text translation** below the image includes the full result even when a label is ellipsized or a block has no usable geometry.

The app samples large photos and applies EXIF orientation once before passing the same upright bitmap to ML Kit and the preview. The preview fits that bitmap with letterboxing and maps the OCR corners through the same zoom and pan. It uses ML Kit blocks rather than lines to preserve sentence context and reduce model calls. Blocks translate independently in horizontal reading order, usually with one prompt each (long blocks are chunked), so a model cannot shorten the list by merging blocks. Blocks containing only numbers, punctuation, and whitespace are kept as-is; Latin text is not assumed to be in the target language.

Block progress and **Cancel** are available during translation, and completed blocks remain visible after cancellation. Editing the combined OCR text switches to plain-text translation because arbitrary edits cannot reliably be assigned back to image regions. Restore the original text to re-enable the overlay.

## Host model smoke test

With the llama.cpp submodule checked out, install a host C/C++ toolchain, CMake 3.31 or newer, JDK 21, and `kotlinc` (Kotlin 2.x). Then run:

```sh
GGUF_PATH=/path/to/Hy-MT3-1.8B-Q4_K_M.gguf bash tools/host-smoke/run.sh
```

The smoke test compiles the app's `TranslationText.kt` directly and uses its native `Inference` implementation at four threads. It checks four sample translations, including that Japanese → Traditional Chinese produces Han with no kana. Outputs can vary with sampling; host tok/s are not vivo measurements. Set `HOST_SMOKE_BUILD_DIR` to reuse a native build directory across runs. If the GGUF path is unset or missing, the script skips before building anything. Android CI runs unit tests and the offline manifest check without downloading a model.

## NPU status

NPU is not pursued. The accompanying orchestration feasibility report (`evidence-feasibility/REPORT.md`, *Feasibility Report: Running `tencent/Hy-MT3-1.8B` on MediaTek Dimensity 9400 NPU vs `llama.cpp`*) identifies custom model export and MediaTek toolchain barriers. This app uses the report's CPU/KleidiAI recommendation; it does not claim vivo performance measurements.

## Upstream and licensing

App code is MIT. See [NOTICE.md](NOTICE.md) for the llama.cpp pin, Android example attribution, and third-party dependencies.
