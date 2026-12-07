plugins {
    id("com.android.application")
    kotlin("android")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "ru.govorun.intercom"
    compileSdk = 36
    defaultConfig {
        applicationId = "ru.govorun.intercom"
        minSdk = 28
        targetSdk = 36
        versionCode = 4
        versionName = "0.2.0-alpha02"
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    sourceSets["main"].assets.srcDir("../legal/public")
    buildTypes {
        release { isMinifyEnabled = false }
        create("alpha") {
            initWith(getByName("release"))
            applicationIdSuffix = ".alpha"
            isDebuggable = false
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
        }
    }
    packaging.resources.excludes += setOf("META-INF/DEPENDENCIES", "META-INF/INDEX.LIST")
}
kotlin { compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
dependencies {
    implementation(project(":shared"))
    implementation(platform("androidx.compose:compose-bom:2025.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.9.4")
    implementation("io.github.webrtc-sdk:android:150.7871.09")
    implementation("io.livekit:livekit-android:2.31.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.zxing:core:3.5.4")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    testImplementation("junit:junit:4.13.2")
}

// Resource-based tests need a single filesystem root. Windows checkouts with a redirected
// build directory can run them from an ASCII-only copy on the SDK drive.
val captures=providers.gradleProperty("screenshots").isPresent
if (captures || rootDir.toPath().root == layout.buildDirectory.get().asFile.toPath().root) {
    android {
        testOptions.unitTests.isIncludeAndroidResources = true
        sourceSets["test"].java.srcDir("src/robolectric/kotlin")
        if(captures) sourceSets["test"].java.srcDir("src/screenshots/kotlin")
    }
    dependencies { testImplementation("org.robolectric:robolectric:4.16.1") }
    tasks.withType<Test>().configureEach {
        systemProperty("robolectric.dependency.repo.url","https://repo.maven.apache.org/maven2")
        systemProperty("govorun.screens",layout.buildDirectory.dir("screenshots").get().asFile.absolutePath)
        maxHeapSize = "1300m"
    }
}
