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

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "LumenCam"

include(":app")
include(":core:domain")
include(":core:camera")
include(":core:rendering")
include(":core:data")
include(":core:designsystem")
include(":feature:eraser")
include(":feature:cleanshot")
include(":feature:livetovideo")
include(":feature:lutstudio")
include(":feature:superres")
include(":benchmark")
