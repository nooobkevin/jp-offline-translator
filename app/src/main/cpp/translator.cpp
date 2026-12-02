#include "inference.h"

#include <android/log.h>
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
}

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_nooobkevin_jpoffline_NativeEngine_create(JNIEnv *, jobject) {
    static const bool initialized = [] {
        llama_log_set([](ggml_log_level level, const char *text, void *) {
            if (level >= GGML_LOG_LEVEL_WARN && level != GGML_LOG_LEVEL_CONT) {
                __android_log_write(ANDROID_LOG_WARN, tag, text);
            }
        }, nullptr);
        llama_backend_init();
        return true;
    }();
    return initialized ? reinterpret_cast<jlong>(new Inference()) : 0;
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

extern "C" JNIEXPORT void JNICALL
Java_io_github_nooobkevin_jpoffline_NativeEngine_load(JNIEnv *env, jobject, jlong handle,
                                                     jbyteArray path, jboolean reload) {
    try {
        const auto ms = engine(handle)->load(bytes(env, path), reload);
        __android_log_print(ANDROID_LOG_INFO, tag, "Model ready: load_ms=%.1f", ms);
    } catch (const std::exception &error) {
        report(env, error);
    }
}

extern "C" JNIEXPORT jdoubleArray JNICALL
Java_io_github_nooobkevin_jpoffline_NativeEngine_translate(JNIEnv *env, jobject, jlong handle,
                                                          jbyteArray prompt, jint threads, jobject sink) {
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
        });
        const jdouble values[] = {stats.load_ms, stats.prefill_per_second, stats.decode_per_second,
                                  stats.hit_limit ? 1.0 : 0.0};
        auto result = env->NewDoubleArray(4);
        if (result) env->SetDoubleArrayRegion(result, 0, 4, values);
        return result;
    } catch (const std::exception &error) {
        report(env, error);
        return nullptr;
    }
}
