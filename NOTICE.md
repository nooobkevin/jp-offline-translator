# Third-party notices

- **llama.cpp** (MIT): git submodule at `0df40737cdbfc607aab2f21a5b75eec6d36be656`. The JNI implementation follows the model-load, context, and decode approach in the official `examples/llama.android/lib/src/main/cpp/ai_chat.cpp` and uses llama.cpp's public C API. Upstream license: `third_party/llama.cpp/LICENSE`.
- **Arm KleidiAI** (Apache-2.0): the ARM build fetches v1.32.0 through llama.cpp's pinned, checksum-verified CMake configuration.
- **ML Kit Text Recognition Japanese**: Google's bundled on-device SDK, subject to the [ML Kit terms](https://developers.google.com/ml-kit/terms).
- **ML Kit on-device Translation (Lite)**: subject to Google's [translation terms](https://developers.google.com/ml-kit/language/translation/translation-terms). Lite includes Google's unmodified attribution badge from the [official badge package](https://docs.cloud.google.com/static/translate/images/google-translate-attribution.zip).
- **CameraX** (Apache-2.0): androidx.camera preview and still capture libraries. The [CameraXBasic sample](https://github.com/android/camera-samples/tree/main/CameraXBasic) was consulted for lifecycle binding and capture.
- **Reference projects, not vendored**: [`ciddwd/overlay-translator`](https://github.com/ciddwd/overlay-translator) (Apache-2.0), consulted for bundled ML Kit OCR and llama.cpp/KleidiAI build patterns; [`artsaraiva/yomu`](https://github.com/artsaraiva/yomu) (AGPL-3.0), consulted for OCR/translation separation, byte-streaming, and cancellation patterns. No source was copied from either.
- **Tencent Hy-MT3**: model weights are separate, Apache-2.0, and not redistributed. The app uses the official prompt formats and one-turn chat template from Tencent's model card and tokenizer configuration.
