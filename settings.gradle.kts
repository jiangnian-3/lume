@file:Suppress("UnstableApiUsage") // dependencyResolutionManagement / RepositoriesMode still @Incubating

pluginManagement {
    resolutionStrategy {
        eachPlugin {
            // AGP 9.x marker lookup can fail on otherwise healthy Google Maven access in CI.
            // Resolve the first-party Android plugin IDs directly to AGP's implementation module.
            if (requested.id.id in setOf("com.android.application", "com.android.library", "com.android.test")) {
                useModule("com.android.tools.build:gradle:${requested.version}")
            }
        }
    }
    repositories {
        gradlePluginPortal()
        google()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // Robolectric's instrumented Android platform jars are large and Maven Central can rate-limit
        // shared CI egress with HTTP 429. Use Google's Central mirror for these two modules first;
        // keep Maven Central below as a fallback for artifacts not yet mirrored.
        maven("https://maven-central.storage-download.googleapis.com/maven2/") {
            name = "MavenCentralGoogleMirror"
            content {
                includeModule("org.robolectric", "android-all")
                includeModule("org.robolectric", "android-all-instrumented")
            }
        }
        mavenCentral()
    }
}

rootProject.name = "Lume"
include(":app")
include(":core:model")
include(":core:common")
include(":core:data")
include(":core:ui")
include(":feature:comics")
include(":feature:novel")
include(":baselineprofile")
include(":core:translate")
// The translation add-on needs the bergamot-translator submodule (git submodule update --init
// --recursive); without it the rest of the project still builds.
if (file("translate-addon/third_party/bergamot-translator/CMakeLists.txt").exists()) {
    include(":translate-addon")
}
