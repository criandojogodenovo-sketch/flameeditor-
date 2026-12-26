// ============================================================================
// fe_dsp_test.cpp — Testes PCM do DSP (host, sem Android).
// Correm na CI (ctest) e localmente via cmake -DFE_BUILD_TESTS=ON.
// ============================================================================
#include "fe_dsp.h"
#include <cstdio>
#include <cmath>
#include <cassert>
#include <string>

using namespace fe;

static int g_fail = 0;
#define CHECK(cond, msg) do { if (!(cond)) { printf("FAIL: %s\n", msg); ++g_fail; } \
                              else { printf("ok:   %s\n", msg); } } while (0)

static bool nearly(float a, float b, float eps = 1e-6f) {
    return std::fabs(a - b) <= eps;
}

int main() {
    // ---- ganho ----
    std::vector<float> g1 = {0.5f, -0.5f, 0.25f};
    apply_gain(g1, 2.0f);
    CHECK(nearly(g1[0], 1.0f) && nearly(g1[1], -1.0f) && nearly(g1[2], 0.5f),
          "gain 2x aplica e clampa");

    std::vector<float> g2(1000, 0.5f);
    CHECK(apply_gain(g2, 0.5f) == 1000, "apply_gain devolve tamanho");
    CHECK(nearly(g2[0], 0.25f), "gain 0.5x correcto");

    // ---- mistura ----
    std::vector<float> a = {0.3f, 0.4f};
    std::vector<float> b = {0.2f, -0.9f};
    std::vector<float> out(2);
    mix(a, b, out);
    CHECK(nearly(out[0], 0.5f) && nearly(out[1], -0.5f), "mix soma com clamp inferior");

    std::vector<float> a2 = {0.8f, 0.9f};
    std::vector<float> b2 = {0.5f, 0.6f};
    mix(a2, b2, out);
    CHECK(nearly(out[0], 1.0f) && nearly(out[1], 1.0f), "mix clamp superior em 1.0");

    // ---- corte à amostra ----
    std::vector<float> c = {1,2,3,4,5,6,7,8,9,10};
    auto r1 = cut_samples(c, 3, 6);              // remove 4,5,6
    std::vector<float> exp1 = {1,2,3,7,8,9,10};
    CHECK(r1 == exp1, "cut remove [3,6) exacto");

    auto r2 = cut_samples(c, 0, 0);
    CHECK(r2 == c, "cut vazio devolve copia identica");

    auto r3 = cut_samples(c, 8, 20);             // clamp do fim
    std::vector<float> exp3 = {1,2,3,4,5,6,7,8};
    CHECK(r3 == exp3, "cut clamp no fim do material");

    auto r4 = cut_samples(c, 5, 5);
    CHECK(r4 == c, "cut start==end devolve copia");

    // ---- deriva A/V ----
    // 40 ms de deriva = 40 000 000 ns de diferença entre PTS vídeo/áudio
    CHECK(std::fabs(av_drift_ms(1'000'000'000LL, 1'000'040'000LL) - 0.04) < 1e-9,
          "drift +40ms quando video a frente");
    CHECK(std::fabs(av_drift_ms(1'000'000'000LL, 1'000'000'000LL) - 0.0) < 1e-9,
          "drift zero com pts iguais");
    CHECK(std::fabs(av_drift_ms(1'000'040'000LL, 1'000'000'000LL) + 0.04) < 1e-9,
          "drift negativo quando audio a frente");


    // ---- medições (M0-A.1) ----
    // RMS de sinusoide amplitude 0.5 em 1kHz@48kHz: esperado 0.5/sqrt(2)=0.3536
    std::vector<float> sine(48000);
    for (size_t i = 0; i < sine.size(); ++i)
        sine[i] = 0.5f * std::sin(2.0 * M_PI * 1000.0 * i / 48000.0);
    double rmsSine = measure_rms(sine);
    CHECK(std::fabs(rmsSine - 0.5 / std::sqrt(2.0)) < 1e-3,
          "RMS de sinusoide 0.5 ~ 0.3536");
    // a amostra 12000 é um zero-crossing: RMS da janela nao é zero
    CHECK(measure_rms({sine.begin() + 11900, sine.begin() + 12100}) > 0.3,
          "RMS de janela no zero-crossing ainda mede energia");

    // ganho medido por RMS: ganho 2x -> RMS dobra
    std::vector<float> gained = sine;
    apply_gain(gained, 2.0f);   // 0.5*2 = 1.0 -> satura tudo em 1.0? nao: 1.0 clamp
    // (0.5*2=1.0 -> clamp: apenas pico satura; RMS~0.707)
    CHECK(std::fabs(measure_peak(gained) - 1.0f) < 1e-6, "peak apos gain 2x = 1.0");
    CHECK(clipped_samples(gained) > 400, "gain 2x satura amostras (esperado)");

    std::vector<float> gainedSoft = sine;
    apply_gain(gainedSoft, 0.5f);
    double ratioRms = measure_rms(gainedSoft) / rmsSine;
    CHECK(std::fabs(ratioRms - 0.5) < 1e-3, "ganho 0.5 medido por RMS");

    std::vector<float> pk1 = {0.2f, -0.7f, 0.4f};
    CHECK(measure_peak(pk1) == 0.7f, "peak absoluto correcto");
    std::vector<float> pk2 = {0.5f, 1.0f, -1.0f, 0.3f};
    CHECK(clipped_samples(pk2) == 2, "clipped conta +-1.0");

    printf(g_fail == 0 ? "DSP TESTS PASSED\n" : "DSP TESTS FAILED (%d)\n", g_fail);
    return g_fail == 0 ? 0 : 1;
}
