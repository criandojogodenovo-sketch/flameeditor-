# Dependências e licenças — M0-A

Todas as dependências directas do projecto (verificado a 2026-12-26).

## Runtime (APK)

| Dependência | Versão | Licença | Uso |
| --- | --- | --- | --- |
| `com.google.oboe:oboe` | 1.9.3 | Apache-2.0 | Saída de áudio low-latency (callback de render + DSP) |
| `androidx.core:core-ktx` | 1.15.0 | Apache-2.0 | FileProvider (partilha do relatório) |
| `androidx.appcompat:appcompat` | 1.7.0 | Apache-2.0 | Tema base da Activity |

Ficheiro de licença do Oboe incluído em `docs/licenses/` (NOTICE do AAR).

## Build / ferramentas (não vão para o APK)

| Componente | Versão | Licença |
| --- | --- | --- |
| Kotlin (stdlib + Gradle plugin) | 2.1.21 | Apache-2.0 |
| Android Gradle Plugin | 8.13.2 | Apache-2.0 (binário)/AOSP |
| Android SDK platform | android-35 | SDK Terms |
| Android NDK | r27c (27.2.12479018) | SDK Terms |
| CMake | 3.22.1 (na CI via NDK) | BSD-3-Clause |
| Gradle | 8.13 (wrapper) | Apache-2.0 |
| JDK (Temurin na CI) | 21 | GPLv2+CE |
| AndroidX Test / Espresso (só androidTest) | 1.2.1 / 3.6.1 | Apache-2.0 |

## Transitivas conhecidas

`androidx.core` puxa `androidx.annotation`, `androidx.lifecycle:*`,
`androidx.versionedparcelable` — todas Apache-2.0 (AndroidX).
Oboe tem bundle r8/proguard embutido; sem dependências Java adicionais.

A gerar de novo com precisão de versões resolvidas:
`./gradlew app:dependencies --configuration releaseRuntimeClasspath`.
