pluginManagement {
    repositories {
        google()
        // Prefer Google's Asia-Pacific Maven Central mirror to avoid intermittent
        // Maven Central HTTP 429 rate limits on hosted CI runners.
        maven {
            name = "GoogleMavenCentralMirror"
            url = uri("https://maven-central-asia.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // Keep Maven Central as a fallback if the regional mirror is unavailable.
        maven {
            name = "GoogleMavenCentralMirror"
            url = uri("https://maven-central-asia.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
    }
}

rootProject.name = "Oreshnik"
include(":app", ":xserver")
