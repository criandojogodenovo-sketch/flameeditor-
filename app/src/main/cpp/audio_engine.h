// audio_engine.h — saída Oboe M0-A (ganho/mistura via fe_dsp.h)
#pragma once

#include <memory>
#include <cstdint>
#include <atomic>

class AudioEngine {
public:
    AudioEngine();
    ~AudioEngine();
    bool start(int32_t sampleRate = 48000);
    void stop();
    void setGain(float gain);
    uint64_t framesWritten() const;
    int32_t sampleRate() const;
    uint64_t startedAtNanos() const;

private:
    struct Impl;
    std::unique_ptr<Impl> p_;
};
