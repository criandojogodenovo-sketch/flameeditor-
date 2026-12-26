// ============================================================================
// fe_jni.cpp — Ponte JNI: DSP de áudio (gain/mix/cut/drift) + AudioEngine Oboe
// ============================================================================
#include <jni.h>
#include <android/log.h>
#include <cstdint>
#include <vector>

#include "audio_engine.h"
#include "fe_dsp.h"

#define LOG_TAG "fe_jni"
#define ALOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {
AudioEngine g_engine;
}

extern "C" {

JNIEXPORT jboolean JNICALL
Java_dev_fe_m0a_NativeLib_audioStart(JNIEnv*, jobject, jint sampleRate) {
    return g_engine.start(sampleRate) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_dev_fe_m0a_NativeLib_audioStop(JNIEnv*, jobject) {
    g_engine.stop();
}

JNIEXPORT void JNICALL
Java_dev_fe_m0a_NativeLib_audioSetGain(JNIEnv*, jobject, jfloat gain) {
    g_engine.setGain(gain);
}

JNIEXPORT jlong JNICALL
Java_dev_fe_m0a_NativeLib_audioFramesWritten(JNIEnv*, jobject) {
    return static_cast<jlong>(g_engine.framesWritten());
}

JNIEXPORT jint JNICALL
Java_dev_fe_m0a_NativeLib_audioSampleRate(JNIEnv*, jobject) {
    return g_engine.sampleRate();
}

// ---- DSP directo (testável no aparelho) ----

JNIEXPORT jfloatArray JNICALL
Java_dev_fe_m0a_NativeLib_dspApplyGain(JNIEnv* env, jobject, jfloatArray pcm, jfloat gain) {
    jsize n = env->GetArrayLength(pcm);
    std::vector<float> buf(static_cast<size_t>(n));
    env->GetFloatArrayRegion(pcm, 0, n, buf.data());
    fe::apply_gain({buf.data(), buf.size()}, gain);
    jfloatArray out = env->NewFloatArray(n);
    env->SetFloatArrayRegion(out, 0, n, buf.data());
    return out;
}

JNIEXPORT jfloatArray JNICALL
Java_dev_fe_m0a_NativeLib_dspMix(JNIEnv* env, jobject,
                                 jfloatArray a, jfloatArray b) {
    const jsize na = env->GetArrayLength(a);
    const jsize nb = env->GetArrayLength(b);
    std::vector<float> va(static_cast<size_t>(na)), vb(static_cast<size_t>(nb));
    env->GetFloatArrayRegion(a, 0, na, va.data());
    env->GetFloatArrayRegion(b, 0, nb, vb.data());
    std::vector<float> out(std::max(na, nb), 0.0f);
    fe::mix(va, vb, out);
    jfloatArray r = env->NewFloatArray(static_cast<jsize>(out.size()));
    env->SetFloatArrayRegion(r, 0, static_cast<jsize>(out.size()), out.data());
    return r;
}

JNIEXPORT jfloatArray JNICALL
Java_dev_fe_m0a_NativeLib_dspCut(JNIEnv* env, jobject,
                                 jfloatArray pcm, jlong cutStart, jlong cutEnd) {
    const jsize n = env->GetArrayLength(pcm);
    std::vector<float> v(static_cast<size_t>(n));
    env->GetFloatArrayRegion(pcm, 0, n, v.data());
    auto r = fe::cut_samples(v, static_cast<size_t>(cutStart),
                             static_cast<size_t>(cutEnd));
    jfloatArray out = env->NewFloatArray(static_cast<jsize>(r.size()));
    env->SetFloatArrayRegion(out, 0, static_cast<jsize>(r.size()), r.data());
    return out;
}

JNIEXPORT jdouble JNICALL
Java_dev_fe_m0a_NativeLib_dspAvDriftMs(JNIEnv*, jobject,
                                       jlong audioPtsNs, jlong videoPtsNs) {
    return fe::av_drift_ms(static_cast<int64_t>(audioPtsNs),
                           static_cast<int64_t>(videoPtsNs));
}


// ---- medições DSP (M0-A.1) ----

JNIEXPORT jdouble JNICALL
Java_dev_fe_m0a_NativeLib_dspMeasureRms(JNIEnv* env, jobject, jfloatArray pcm) {
    jsize n = env->GetArrayLength(pcm);
    std::vector<float> buf(static_cast<size_t>(n));
    env->GetFloatArrayRegion(pcm, 0, n, buf.data());
    return fe::measure_rms(buf);
}

JNIEXPORT jfloat JNICALL
Java_dev_fe_m0a_NativeLib_dspMeasurePeak(JNIEnv* env, jobject, jfloatArray pcm) {
    jsize n = env->GetArrayLength(pcm);
    std::vector<float> buf(static_cast<size_t>(n));
    env->GetFloatArrayRegion(pcm, 0, n, buf.data());
    return fe::measure_peak(buf);
}

JNIEXPORT jlong JNICALL
Java_dev_fe_m0a_NativeLib_dspClippedSamples(JNIEnv* env, jobject, jfloatArray pcm) {
    jsize n = env->GetArrayLength(pcm);
    std::vector<float> buf(static_cast<size_t>(n));
    env->GetFloatArrayRegion(pcm, 0, n, buf.data());
    return static_cast<jlong>(fe::clipped_samples(buf));
}

} // extern "C"
