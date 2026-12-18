// Temporary host benchmark DLL only. Never link this into the Android app.
// Keep OboeSpeechResampler.kt's JNI calls, input copy and direct output buffer.
#include <jni.h>
#include <new>
#include <vector>

#include "linear_3x.h"

namespace {
constexpr int kInputRate = 16000;

struct LinearState {
    LinearState() : input(kInputRate / 5) {}
    std::vector<int16_t> input;
    Linear3x filter;
};
}

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_shaonialife_carptocar_audio_OboeResamplerNative_create(
        JNIEnv *, jobject, jint inputRate, jint channels) {
    if (inputRate != kInputRate || channels != 1) return 0;
    try {
        return reinterpret_cast<jlong>(new LinearState());
    } catch (const std::bad_alloc &) {
        return 0;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_shaonialife_carptocar_audio_OboeResamplerNative_process(
        JNIEnv *env, jobject, jlong handle, jbyteArray pcm, jobject outputBuffer) {
    auto *state = reinterpret_cast<LinearState *>(handle);
    if (!state || !pcm || !outputBuffer) return -1;
    auto *output = static_cast<int16_t *>(env->GetDirectBufferAddress(outputBuffer));
    const jint bytes = env->GetArrayLength(pcm);
    const jlong capacityBytes = env->GetDirectBufferCapacity(outputBuffer);
    const auto samples = static_cast<size_t>(bytes) / sizeof(int16_t);
    if (!output || bytes % sizeof(int16_t) != 0 || samples > state->input.size() ||
            capacityBytes < 3LL * bytes) return -1;

    env->GetByteArrayRegion(pcm, 0, bytes, reinterpret_cast<jbyte *>(state->input.data()));
    if (env->ExceptionCheck()) return -1;
    return state->filter.process(state->input.data(), static_cast<int>(samples), output);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_shaonialife_carptocar_audio_OboeResamplerNative_destroy(
        JNIEnv *, jobject, jlong handle) {
    delete reinterpret_cast<LinearState *>(handle);
}
