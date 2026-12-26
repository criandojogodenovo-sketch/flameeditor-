// ============================================================================
// fe_dsp.h — DSP de áudio partilhado M0-A (C++20, sem dependências de Android)
// Ganho, mistura e corte à amostra (sample-accurate). Usado por:
//   - Android: Oboe callback (app/src/main/cpp/audio_engine.cpp)
//   - Testes PCM: teste unitário host (cmake -DFE_BUILD_TESTS=ON)
// M0-B (desktop) reutiliza este ficheiro tal como está.
// ============================================================================
#pragma once

#include <cstdint>
#include <cstddef>
#include <cmath>
#include <vector>
#include <algorithm>
#include <span>

namespace fe {

/// Ganho linear aplicado com clamp [-1,1] por canal.
/// Retorna o número de amostras processadas.
inline size_t apply_gain(std::span<float> pcm, float gain) {
    for (float& s : pcm) {
        s *= gain;
        if (s > 1.0f)  s = 1.0f;
        if (s < -1.0f) s = -1.0f;
    }
    return pcm.size();
}

/// Mistura N faixas de mesmo tamanho (float interleaved) num buffer de saída.
/// `tracks` tem channels*M amostras cada; soma com clamp por amostra.
inline void mix(std::span<const float> a, std::span<const float> b, std::span<float> out) {
    const size_t n = std::min({a.size(), b.size(), out.size()});
    for (size_t i = 0; i < n; ++i) {
        out[i] = std::clamp(a[i] + b[i], -1.0f, 1.0f);
    }
}

/// Corte à amostra: devolve o segmento [cut_start, cut_end) do material,
/// concatenando antes + depois (edição não-destrutiva).
inline std::vector<float> cut_samples(std::span<const float> pcm,
                                     size_t cut_start, size_t cut_end) {
    std::vector<float> out;
    if (cut_start >= cut_end || cut_start > pcm.size()) {
        out.assign(pcm.begin(), pcm.end());
        return out;
    }
    const size_t start = std::min(cut_start, pcm.size());
    const size_t end   = std::min(cut_end,   pcm.size());
    out.reserve(pcm.size() - (end - start));
    out.insert(out.end(), pcm.begin(), pcm.begin() + start);
    out.insert(out.end(), pcm.begin() + end, pcm.end());
    return out;
}


/// Medição de RMS (M0-A.1): janela de energia com amplitude conhecida —
/// usada para medir ganho real do DSP sem depender de amostra pontual
/// (uma sinusoide 1kHz@48kHz cruza zero exactamente na amostra 12000).
inline double measure_rms(std::span<const float> pcm) {
    if (pcm.empty()) return 0.0;
    double acc = 0.0;
    for (float s : pcm) acc += static_cast<double>(s) * s;
    return std::sqrt(acc / pcm.size());
}

/// Pico absoluto do buffer.
inline float measure_peak(std::span<const float> pcm) {
    float p = 0.0f;
    for (float s : pcm) p = std::max(p, std::fabs(s));
    return p;
}

/// Amostras saturadas em ±1.0 (clipping efectivo vs esperado).
inline size_t clipped_samples(std::span<const float> pcm) {
    size_t n = 0;
    for (float s : pcm) if (s >= 0.999999f || s <= -0.999999f) ++n;
    return n;
}

/// Medição de deriva A/V em ms (positivo = vídeo à frente do áudio).
inline double av_drift_ms(int64_t audio_pts_ns, int64_t video_pts_ns) {
    return static_cast<double>(video_pts_ns - audio_pts_ns) / 1.0e6;
}

} // namespace fe
