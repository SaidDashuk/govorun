pluginManagement {
    repositories { mavenCentral(); google(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
        google()
        maven("https://jitpack.io") { content { includeModule("com.github.davidliu", "audioswitch") } }
    }
}
rootProject.name = "Govorun"
include(":app", ":shared")
if (providers.gradleProperty("desktop").isPresent) include(":desktop")
