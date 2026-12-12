import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.compose") version "1.10.2"
}

kotlin { jvmToolchain(21) }

dependencies {
    implementation(project(":shared"))
    implementation(compose.desktop.currentOs)
    implementation("org.jetbrains.compose.material:material:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.10.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.10.2")
    implementation("io.github.jaredmdobson:concentus:1.0.2")
    implementation("org.jmdns:jmdns:3.6.3")
    implementation("net.java.dev.jna:jna-platform:5.19.1")
    implementation("com.google.zxing:core:3.5.4")
    testImplementation(kotlin("test-junit"))
}

sourceSets.main { resources.srcDir("../legal/public") }
tasks.processResources { from(rootProject.file("design/govorun.svg")) }

compose.desktop {
    application {
        mainClass = "ru.govorun.desktop.MainKt"
        nativeDistributions {
            targetFormats(TargetFormat.Msi)
            packageName = "Govorun"
            packageVersion = "0.4.2"
            description = "Govorun Intercom and Production Console"
            vendor = "Said Nigmatulin"
            modules("java.net.http", "jdk.crypto.ec", "jdk.unsupported")
            windows {
                menu = true
                shortcut = true
                upgradeUuid = "129B0590-5875-4FB5-A264-9DA99C77F2EC"
            }
        }
    }
}
