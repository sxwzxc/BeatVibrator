pluginManagement {
    repositories {
        mavenCentral {
            if (System.getenv("BEATVIBRATOR_MAVEN_CENTRAL") == "google-mirror") {
                url = uri("https://maven-central.storage-download.googleapis.com/maven2")
            }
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
        google()
        mavenCentral {
            if (System.getenv("BEATVIBRATOR_MAVEN_CENTRAL") == "google-mirror") {
                url = uri("https://maven-central.storage-download.googleapis.com/maven2")
            }
        }
    }
}

rootProject.name = "BeatVibrator"
include(":app")
