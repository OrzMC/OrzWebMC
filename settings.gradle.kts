plugins {
    // 本机/CI 没装 JDK 17 时自动下载对应 toolchain（build.gradle.kts 里 jvmToolchain(17)）。
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "orzmc-webmc"
