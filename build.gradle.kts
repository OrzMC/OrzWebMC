import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.serialization") version "2.4.21"
    application
}

group = "orzmc.webmc"
version = "0.2.1"

repositories { mavenCentral() }

dependencies {
    // 直播能力是独立子模块（可整体搬走/复用）；未配置令牌时它不注册任何路由。
    implementation(project(":live"))

    implementation("io.ktor:ktor-server-core-jvm:3.6.1")
    implementation("io.ktor:ktor-server-netty-jvm:3.6.1")
    implementation("io.ktor:ktor-server-content-negotiation-jvm:3.6.1")
    implementation("io.ktor:ktor-serialization-kotlinx-json-jvm:3.6.1")
    implementation("ch.qos.logback:logback-classic:1.5.32")

    testImplementation("io.ktor:ktor-server-test-host-jvm:3.6.1")
    testImplementation(kotlin("test-junit5"))
}

kotlin {
    jvmToolchain(17)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

application {
    mainClass.set("orzmc.webmc.MainKt")
}

tasks.test {
    useJUnitPlatform()
}
