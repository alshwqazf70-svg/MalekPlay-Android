pluginManagement {
    repositories {
        google()
        // Maven Central mirror is also used for plugin marker/artifact fallback
        // when the primary Maven endpoints are temporarily unreachable.
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2/") }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // Google's read-only Maven Central mirror provides a resilient fallback
        // when repo.maven.apache.org is temporarily throttled or unreachable.
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2/") }
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
    }
}

rootProject.name = "MalekPlayer"
include(":app", ":ass-media-local", ":delete-diagnostic")
