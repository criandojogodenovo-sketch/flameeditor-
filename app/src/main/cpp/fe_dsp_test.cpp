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

    printf(g_fail == 0 ? "DSP TESTS PASSED\n" : "DSP TESTS FAILED (%d)\n", g_fail);
    return g_fail == 0 ? 0 : 1;
}
