// ============================================================================
// audio_engine.cpp — Saída Oboe com DSP fe_dsp (ganho/mistura).
// Toca um tom de referência (sweep leve) com ganho aplicado em C++ e expõe
// ao Kotlin o número de amostras escritas (medição da deriva A/V: o Kotlin
// compara o PTS do vídeo com o PTS áudio estimado das amostras consumidas).
// ============================================================================
#include "audio_engine.h"

#include <oboe/Oboe.h>
#include <android/log.h>
#include <cmath>

#include "fe_dsp.h"

#define LOG_TAG "fe_audio"
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define ALOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

/// Callback Oboe: gera float32 stereo @sampleRate, aplica ganho (fe_dsp).
class FeAudioCallback : public oboe::AudioStreamCallback {
public:
    explicit FeAudioCallback(std::atomic<float>& gain,
                             std::atomic<uint64_t>& framesWritten)
        : gain_(gain), frames_(framesWritten) {}

    oboe::DataCallbackResult onAudioReady(oboe::AudioStream* stream,
                                          void* audioData,
                                          int32_t numFrames) override {
        auto* out = static_cast<float*>(audioData);
        const int channels = stream->getChannelCount();
        const float g = gain_.load(std::memory_order_relaxed);
        const double phaseInc = 2.0 * M_PI * 440.0 / stream->getSampleRate();
        for (int i = 0; i < numFrames; ++i) {
            const double v = 0.2 * std::sin(phase_);   // tom de referência
            phase_ = std::fmod(phase_ + phaseInc, 2.0 * M_PI);
            for (int c = 0; c < channels; ++c) out[i * channels + c] = (float) v;
        }
        // DSP partilhado: ganho com clamp por amostra
        fe::apply_gain({out, static_cast<size_t>(numFrames * channels)}, g);
        frames_.fetch_add(static_cast<uint64_t>(numFrames), std::memory_order_relaxed);
        return oboe::DataCallbackResult::Continue;
    }

    void onErrorAfterClose(oboe::AudioStream*, oboe::Result r) override {
        ALOGE("stream de audio fechou com erro: %s", oboe::convertToText(r));
    }

private:
    std::atomic<float>& gain_;
    std::atomic<uint64_t>& frames_;
    double phase_ = 0.0;
};

} // namespace

struct AudioEngine::Impl {
    std::shared_ptr<oboe::AudioStream> stream;
    std::shared_ptr<FeAudioCallback> callback;
    std::atomic<float> gain{1.0f};
    std::atomic<uint64_t> framesWritten{0};
    std::atomic<uint64_t> startedAtNanos{0};
};

AudioEngine::AudioEngine() : p_(std::make_unique<Impl>()) {}
AudioEngine::~AudioEngine() { stop(); }

bool AudioEngine::start(int32_t sampleRate) {
    if (p_->stream) return true;

    p_->callback = std::make_shared<FeAudioCallback>(p_->gain, p_->framesWritten);

    std::shared_ptr<oboe::AudioStream> raw;
    oboe::AudioStreamBuilder b;
    b.setDirection(oboe::Direction::Output);
    b.setPerformanceMode(oboe::PerformanceMode::LowLatency);
    b.setSharingMode(oboe::SharingMode::Exclusive);
    b.setFormat(oboe::AudioFormat::Float);
    b.setChannelCount(oboe::ChannelCount::Stereo);
    b.setSampleRate(sampleRate);
    b.setDataCallback(p_->callback);
    b.setErrorCallback(p_->callback);
    oboe::Result r = b.openStream(raw);
    if (r != oboe::Result::OK) {
        ALOGE("openStream falhou: %s", oboe::convertToText(r));
        return false;
    }
    p_->stream = raw;   // shared_ptr: posse partilhada
    ALOGI("stream aberto: %d Hz, %d canais, %s",
          p_->stream->getSampleRate(), p_->stream->getChannelCount(),
          p_->stream->getPerformanceMode() == oboe::PerformanceMode::LowLatency
              ? "low-latency" : "none");
    p_->startedAtNanos.store(static_cast<uint64_t>(
        std::chrono::duration_cast<std::chrono::nanoseconds>(
            std::chrono::steady_clock::now().time_since_epoch()).count()));
    r = p_->stream->requestStart();
    if (r != oboe::Result::OK) {
        ALOGE("requestStart falhou: %s", oboe::convertToText(r));
        return false;
    }
    return true;
}

void AudioEngine::stop() {
    if (p_->stream) {
        p_->stream->close();
        p_->stream.reset();
    }
}

void AudioEngine::setGain(float g) { p_->gain.store(g, std::memory_order_relaxed); }
uint64_t AudioEngine::framesWritten() const { return p_->framesWritten.load(); }
int32_t AudioEngine::sampleRate() const { return p_->stream ? p_->stream->getSampleRate() : 0; }
uint64_t AudioEngine::startedAtNanos() const { return p_->startedAtNanos.load(); }
