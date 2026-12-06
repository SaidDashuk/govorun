plugins {
    id("com.android.application") version "8.13.0" apply false
    id("com.android.library") version "8.13.0" apply false
    kotlin("multiplatform") version "2.3.10" apply false
    kotlin("android") version "2.3.10" apply false
    kotlin("plugin.serialization") version "2.3.10" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.3.10" apply false
}

// On Windows Gradle test workers can misread a non-ASCII absolute classpath.
if (System.getProperty("os.name").startsWith("Windows") &&
    rootDir.path.any { it.code > 127 }) {
    val safeRoot = file(System.getProperty("java.io.tmpdir")).resolve("govorun-" + rootDir.absolutePath.hashCode().toUInt())
    subprojects { layout.buildDirectory.set(safeRoot.resolve(name)) }
    tasks.register("printOutput") { doLast { println(safeRoot.absolutePath) } }
}
