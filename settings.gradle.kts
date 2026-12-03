pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io") { content { includeGroup("com.github.topjohnwu.libsu") } }
    // GeckoView is published only here, and only this group lives on this host.
    maven("https://maven.mozilla.org/maven2") { content { includeGroup("org.mozilla.geckoview") } }
    }
}
rootProject.name = "AndroidHarness"
include(":app")
if (providers.gradleProperty("distribution").orNull == "play") include(":local_gpu")
