// Leklaro Screen Recorder — Gradle settings.
//
// Offline builds: if scripts/seed-gradle-cache.py has populated a local
// Maven repository (default ~/.cache/screen-recorder-maven, override with
// the SCREEN_RECORDER_LOCAL_MAVEN environment variable), it is added as the
// FIRST repository so `./gradlew --offline assembleDebug` works on machines
// where Java has no outbound network. On normal machines the directory does
// not exist and google()/mavenCentral()/gradlePluginPortal() are used.
//
// Note: pluginManagement{} is extracted and evaluated separately, so the
// local-repo path is computed inside each block rather than shared.
import java.io.File

pluginManagement {
    repositories {
        val localMaven = System.getenv("SCREEN_RECORDER_LOCAL_MAVEN")
            ?.let { File(it) }
            ?: File(System.getenv("HOME") ?: System.getProperty("user.home"),
                ".cache/screen-recorder-maven")
        if (localMaven.isDirectory) {
            maven { url = localMaven.toURI() }
        }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        val localMaven = System.getenv("SCREEN_RECORDER_LOCAL_MAVEN")
            ?.let { File(it) }
            ?: File(System.getenv("HOME") ?: System.getProperty("user.home"),
                ".cache/screen-recorder-maven")
        if (localMaven.isDirectory) {
            maven { url = localMaven.toURI() }
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "screen-recorder-android"
include(":app")
