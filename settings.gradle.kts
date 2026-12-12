pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // Mirror the exact Maven Central coordinates only for ZXing. GitHub runners can hit
        // rate limits on repo.maven.apache.org; never broaden this repository's search scope.
        exclusiveContent {
            forRepository { maven("https://maven-central.storage-download.googleapis.com/maven2") }
            filter { includeGroup("com.google.zxing") }
        }
        google()
        mavenCentral()
        maven("https://jitpack.io") { content { includeGroupByRegex("com\\.github\\.MuntashirAkon(\\..*)?") } }
    }
}
rootProject.name = "RelayADB"
include(":app")
