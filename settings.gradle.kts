pluginManagement {
    repositories {
        google()
        if (System.getenv("CI").equals("true", ignoreCase = true)) {
            maven("https://maven-central.storage-download.googleapis.com/maven2/")
            mavenCentral()
        } else {
            mavenCentral()
            maven("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        if (System.getenv("CI").equals("true", ignoreCase = true)) {
            maven("https://maven-central.storage-download.googleapis.com/maven2/")
            mavenCentral()
        } else {
            mavenCentral()
            maven("https://maven-central.storage-download.googleapis.com/maven2/")
        }
    }
}
rootProject.name = "PrismAura"
include(":app", ":release-smoke")
