pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
    }
}

rootProject.name = "syzygy-services-android"

// Off by default: builds against a local Foundation checkout instead of the published library.
// Turn on with the SYZYGY_LOCAL_FOUNDATION environment variable, or with syzygy.localFoundation
// in the untracked local.properties. The value is the path to the Foundation folder. Never commit it.
val localFoundation: String? =
    System.getenv("SYZYGY_LOCAL_FOUNDATION")
        ?: java.util.Properties()
            .apply { file("local.properties").takeIf { it.isFile }?.reader()?.use { load(it) } }
            .getProperty("syzygy.localFoundation")
if (!localFoundation.isNullOrBlank()) {
    logger.lifecycle("Using the local Foundation at $localFoundation")
    includeBuild(localFoundation) {
        dependencySubstitution {
            substitute(module("com.github.Syzygy-Hub:syzygy-foundation-android")).using(project(":"))
        }
    }
}
