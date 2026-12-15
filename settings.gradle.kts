pluginManagement {
    repositories {
        val googleMirror = "https://maven-central.storage-download.googleapis.com/maven2"
        if (System.getenv("BEATVIBRATOR_MAVEN_CENTRAL") == "google-mirror") {
            maven { url = uri(googleMirror) }
            mavenCentral()
        } else {
            mavenCentral()
            maven { url = uri(googleMirror) }
        }
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        val googleMirror = "https://maven-central.storage-download.googleapis.com/maven2"
        google()
        if (System.getenv("BEATVIBRATOR_MAVEN_CENTRAL") == "google-mirror") {
            maven { url = uri(googleMirror) }
            mavenCentral()
        } else {
            mavenCentral()
            maven { url = uri(googleMirror) }
        }
    }
}

rootProject.name = "BeatVibrator"
include(":app")
