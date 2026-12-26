// Kotlin e versões declarados no root (plugins apply false).
// M0-B trará alvo desktop (Skiko). M0-A: JVM puro, ZERO dependências de Android
// (exigência do utilizador: modelo/tempo/grafo sem dependências de Android).
plugins {
    kotlin("jvm")
}
kotlin {
    jvmToolchain(21)
}

dependencies {
    testImplementation(kotlin("test"))
}
