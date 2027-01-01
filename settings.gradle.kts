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

plugins {
    // Normal builds use the URLs in gradle-daemon-jvm.properties. Guard the
    // request itself because even 'apply false' would resolve the plugin.
    val taskNames = gradle.startParameter.taskNames
    if (taskNames.any { it.removePrefix(":") == "updateDaemonJvm" }) {
        id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
    }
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
