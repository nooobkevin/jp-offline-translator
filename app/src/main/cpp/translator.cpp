#include "inference.h"

#include "ggml-vulkan.h"

#include <android/log.h>
#include <cstdlib>
#include <jni.h>

namespace {
constexpr auto tag = "JPTranslator";

std::string bytes(JNIEnv *env, jbyteArray array) {
    std::string text(env->GetArrayLength(array), '\0');
    env->GetByteArrayRegion(array, 0, text.size(), reinterpret_cast<jbyte *>(text.data()));
    return text;
}

Inference *engine(jlong handle) { return reinterpret_cast<Inference *>(handle); }

void report(JNIEnv *env, const std::exception &error) {
    if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
}

constexpr int vulkan_device_index = 0;

ggml_backend_dev_t vulkan_device() {
    static const auto registry = ggml_backend_vk_reg();
    if (!registry) throw std::runtime_error("Vulkan initialization failed");
    if (ggml_backend_reg_dev_count(registry) == 0) throw std::runtime_error("No usable Vulkan GPU found");
    return ggml_backend_reg_dev_get(registry, vulkan_device_index);
}
}

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_nooobkevin_jpoffline_NativeEngine_create(JNIEnv *env, jobject) {
    try {
        static const bool initialized = [] {
            if (setenv("GGML_DISABLE_VULKAN", "1", 1) != 0 ||
                setenv("GGML_VK_DISABLE_COOPMAT", "1", 1) != 0 ||
                setenv("GGML_VK_DISABLE_COOPMAT2", "1", 1) != 0) {
                throw std::runtime_error("Could not configure inference backends.");
            }
            llama_log_set([](ggml_log_level level, const char *text, void *) {
                observe_cpu_context(text);
                LoadStages::observe(text);
                if (level == GGML_LOG_LEVEL_INFO && std::strncmp(text, "kleidiai: ", 10) == 0) {
                    __android_log_write(ANDROID_LOG_INFO, tag, text);
                }
                if (level >= GGML_LOG_LEVEL_WARN && level != GGML_LOG_LEVEL_CONT) {
                    __android_log_write(ANDROID_LOG_WARN, tag, text);
                }
            }, nullptr);
            llama_backend_init();
            return true;
        }();
        return initialized ? reinterpret_cast<jlong>(new Inference()) : 0;
    } catch (const std::exception &error) {
        report(env, error);
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_nooobkevin_jpoffline_NativeEngine_destroy(JNIEnv *, jobject, jlong handle) {
    delete engine(handle);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_nooobkevin_jpoffline_NativeEngine_setCancelled(JNIEnv *, jobject, jlong handle, jboolean cancelled) {
    if (cancelled) engine(handle)->cancel();
    else engine(handle)->reset_cancel();
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_io_github_nooobkevin_jpoffline_NativeEngine_load(JNIEnv *env, jobject, jlong handle,
                                                     jbyteArray path, jboolean gpu, jint threads, jboolean extra_buffers,
                                                     jbyteArray cache_directory, jboolean overlap_cache_verify) {
    try {
        const auto device = gpu ? vulkan_device() : nullptr;
        char description[256] = {};
        if (device) ggml_backend_vk_get_device_description(vulkan_device_index, description, sizeof(description));
        const std::string name = description;
        const auto ms = engine(handle)->load(bytes(env, path), true, device, threads,
            LLAMA_LOAD_MODE_AUTO, extra_buffers, bytes(env, cache_directory), overlap_cache_verify);
        const auto &stages = engine(handle)->load_profile();
        __android_log_print(ANDROID_LOG_INFO, tag,
            "Model ready: load_ms=%.1f open_metadata_ms=%.1f mmap_buffer_setup_ms=%.1f weight_load_repack_ms=%.1f"
            " load_mode=%s mapped_mib=%.2f repacked_mib=%.2f warmup_ms=0 (disabled)",
            ms, stages.metadata_ms, stages.map_setup_ms, stages.weights_ms,
            stages.load_mode, stages.mapped_mib, stages.repacked_mib);
        auto result = env->NewByteArray(name.size());
        if (result && !name.empty()) {
            env->SetByteArrayRegion(result, 0, name.size(), reinterpret_cast<const jbyte *>(name.data()));
        }
        return result;
    } catch (const std::exception &error) {
        report(env, error);
        return nullptr;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_io_github_nooobkevin_jpoffline_NativeEngine_nativeSettings(JNIEnv *env, jobject, jlong handle, jboolean parallel) {
    return env->NewStringUTF(engine(handle)->cpu_settings(parallel).c_str());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_nooobkevin_jpoffline_NativeEngine_nativePromptFits(JNIEnv *env, jobject, jlong handle,
                                                               jbyteArray body, jbyteArray prefix, jint cap) {
    try {
        return engine(handle)->prompt_fits(bytes(env, body), bytes(env, prefix), cap);
    } catch (const std::exception &error) {
        report(env, error);
        return false;
    }
}

extern "C" JNIEXPORT jdoubleArray JNICALL
Java_io_github_nooobkevin_jpoffline_NativeEngine_translate(JNIEnv *env, jobject, jlong handle,
                                                          jbyteArray prompt, jint threads, jint cap,
                                                          jbyteArray prefix, jint batch_threads, jint microbatch,
                                                          jboolean resident_pool, jboolean big_cores,
                                                          jboolean flash_auto, jboolean greedy,
                                                          jboolean detailed, jint warm_mode, jobject sink) {
    try {
        const auto method = env->GetMethodID(env->GetObjectClass(sink), "onBytes", "([B)V");
        if (!method) return nullptr;
        const auto stats = engine(handle)->translate(bytes(env, prompt), threads, [&](const char *piece, int size) {
            auto array = env->NewByteArray(size);
            if (!array) throw std::runtime_error("Could not stream token.");
            env->SetByteArrayRegion(array, 0, size, reinterpret_cast<const jbyte *>(piece));
            env->CallVoidMethod(sink, method, array);
            env->DeleteLocalRef(array);
            if (env->ExceptionCheck()) throw std::runtime_error("Could not stream token.");
        }, cap, bytes(env, prefix), greedy ? Inference::Sampling::Greedy : Inference::Sampling::Automatic, LLAMA_DEFAULT_SEED,
            {batch_threads, microbatch, resident_pool != 0, big_cores != 0, flash_auto != 0}, detailed != 0, nullptr,
            static_cast<Inference::WarmMode>(std::clamp(warm_mode, static_cast<int>(Inference::WarmMode::Default),
                static_cast<int>(Inference::WarmMode::Draft))));
        const jdouble values[] = {stats.load_ms, stats.prefill_per_second, stats.decode_per_second,
                                  stats.hit_limit ? 1.0 : 0.0,
                                  static_cast<double>(stats.prefill_tokens), static_cast<double>(stats.decode_tokens),
                                  stats.prefill_ms, stats.decode_ms, static_cast<double>(stats.reused_tokens), stats.context_ms,
                                  stats.first_token_ms, stats.sampling_ms,
                                  stats.gpu_prefill_wait_ms, stats.gpu_decode_wait_ms,
                                  static_cast<double>(stats.draft_proposed), static_cast<double>(stats.draft_accepted)};
        const auto count = sizeof(values) / sizeof(*values);
        auto result = env->NewDoubleArray(count + stats.decode_samples.size());
        if (result) {
            env->SetDoubleArrayRegion(result, 0, count, values);
            if (!stats.decode_samples.empty()) {
                env->SetDoubleArrayRegion(result, count, stats.decode_samples.size(), stats.decode_samples.data());
            }
        }
        return result;
    } catch (const std::exception &error) {
        report(env, error);
        return nullptr;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_io_github_nooobkevin_jpoffline_NativeEngine_nativeLoadProfile(JNIEnv *env, jobject, jlong handle) {
    const auto &inference = *engine(handle);
    const auto &stages = inference.load_profile();
    char profile[512];
    std::snprintf(profile, sizeof(profile),
        "Model load: %.1f ms\nOpen + metadata: %.1f ms\nMapping + buffer setup: %.1f ms\nWeight load + repack: %.1f ms\n"
        "Load mode: %s; mapped %.2f MiB; repacked %.2f MiB\nWarmup: 0 ms (disabled)\nCPU extra buffers: %s\n"
        "Repack cache: %s; bytes %llu; read %.2f ms; write %.2f ms",
        inference.model_load_ms(), stages.metadata_ms, stages.map_setup_ms, stages.weights_ms,
        stages.load_mode, stages.mapped_mib, stages.repacked_mib, inference.cpu_extra_buffers(),
        stages.cache_status, static_cast<unsigned long long>(stages.cache_bytes), stages.cache_read_ms, stages.cache_write_ms);
    return env->NewStringUTF(profile);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_nooobkevin_jpoffline_NativeEngine_nativePrepareLines(JNIEnv *env, jobject, jlong handle,
        jbyteArray prefix, jint threads, jint batch_threads, jint microbatch, jboolean big_cores, jboolean flash_auto,
        jint width) {
    try {
        engine(handle)->prepare_line_prefix(bytes(env, prefix), threads,
            {batch_threads, microbatch, false, big_cores != 0, flash_auto != 0}, width);
    } catch (const std::exception &error) {
        report(env, error);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_nooobkevin_jpoffline_NativeEngine_nativeDiscardLines(JNIEnv *, jobject, jlong handle) {
    engine(handle)->release_lines();
}

extern "C" JNIEXPORT jdoubleArray JNICALL
Java_io_github_nooobkevin_jpoffline_NativeEngine_nativeTranslateLines(JNIEnv *env, jobject, jlong handle,
        jobjectArray bodies, jbyteArray prefix, jintArray caps, jint threads, jint batch_threads,
        jint microbatch, jboolean big_cores, jboolean flash_auto, jboolean copy_prefix, jint width, jobject sink) {
    try {
        const auto method = env->GetMethodID(env->GetObjectClass(sink), "onLine", "(I[BZ)V");
        if (!method) return nullptr;
        const auto count = env->GetArrayLength(bodies);
        if (width < 1 || width > Inference::max_line_sequences ||
            count < 1 || count > width || env->GetArrayLength(caps) != count) {
            throw std::runtime_error("Invalid parallel translation size.");
        }
        std::vector<std::string> input;
        std::vector<jint> limits(count);
        env->GetIntArrayRegion(caps, 0, count, limits.data());
        if (env->ExceptionCheck()) return nullptr;
        for (int index = 0; index < count; ++index) {
            auto array = static_cast<jbyteArray>(env->GetObjectArrayElement(bodies, index));
            if (!array) throw std::runtime_error("Missing parallel translation prompt.");
            input.push_back(bytes(env, array));
            env->DeleteLocalRef(array);
        }
        const auto stats = engine(handle)->translate_lines(input, bytes(env, prefix), limits, threads,
            {batch_threads, microbatch, false, big_cores != 0, flash_auto != 0}, copy_prefix, nullptr, nullptr, width);
        std::vector<jdouble> values{static_cast<double>(stats.prefill_tokens), static_cast<double>(stats.copied_tokens),
            stats.prefill_ms, stats.decode_ms, stats.setup_ms, stats.first_ms, stats.sampling_ms, stats.prepared_ms};
        for (int index = 0; index < count; ++index) {
            const auto &line = stats.results[index];
            values.push_back(line.tokens.size());
            values.push_back(line.prompt_tokens);
            auto array = env->NewByteArray(line.text.size());
            if (!array) return nullptr;
            env->SetByteArrayRegion(array, 0, line.text.size(), reinterpret_cast<const jbyte *>(line.text.data()));
            env->CallVoidMethod(sink, method, index, array, line.hit_limit ? JNI_TRUE : JNI_FALSE);
            env->DeleteLocalRef(array);
            if (env->ExceptionCheck()) return nullptr;
        }
        values.insert(values.end(), stats.steps.begin(), stats.steps.end());
        auto result = env->NewDoubleArray(values.size());
        if (result) env->SetDoubleArrayRegion(result, 0, values.size(), values.data());
        return result;
    } catch (const std::exception &error) {
        report(env, error);
        return nullptr;
    }
}
