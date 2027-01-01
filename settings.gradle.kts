pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

// Normal builds use the JDK and download URLs in gradle-daemon-jvm.properties.
// Only refreshing those URLs needs a toolchain resolver.
if (
    gradle.startParameter.taskNames.any { it.removePrefix(":") == "updateDaemonJvm" }
) {
    apply(from = "gradle/update-daemon-jvm.settings.gradle.kts")
}

@Suppress("UnstableApiUsage")
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "Webview Kiosk"

include(":app")

include(":adblock")
