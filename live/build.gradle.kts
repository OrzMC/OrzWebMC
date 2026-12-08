import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    `maven-publish`
}

group = "orzmc.webmc"
version = "0.2.0"

repositories { mavenCentral() }

kotlin {
    jvmToolchain(17)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // 只依赖 Ktor 的「服务器路由 + WebSocket」这一层：rtmp/ session/ provider/ 与框架无关，
    // 其它项目可以只依赖本模块后自行接 CLI / 别的框架（见 README）。
    api("io.ktor:ktor-server-core-jvm:3.6.1")
    implementation("io.ktor:ktor-server-websockets-jvm:3.6.1")
    implementation("io.ktor:ktor-serialization-kotlinx-json-jvm:3.6.1")
    implementation("org.slf4j:slf4j-api:2.0.16")

    testImplementation("io.ktor:ktor-server-test-host-jvm:3.6.1")
    testImplementation("io.ktor:ktor-client-websockets-jvm:3.6.1")
    testImplementation(kotlin("test-junit5"))
}

tasks.test {
    useJUnitPlatform()
}

// 只在需要给别的项目复用时执行 `./gradlew :live:publishToMavenLocal`；不发布到中央仓库。
publishing {
    publications {
        create<MavenPublication>("maven") {
            artifactId = "webmc-live"
            from(components["java"])
        }
    }
}
