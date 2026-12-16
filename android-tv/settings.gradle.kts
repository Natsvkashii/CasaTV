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
    }
}

rootProject.name = "CasaTV"
include(":core:model")
include(":core:mix")
include(":core:network")
include(":core:updater")
include(":core:discovery")
include(":app")
include(":server")
include(":mobile")
