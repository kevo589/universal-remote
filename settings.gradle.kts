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

rootProject.name = "TvUniversalRemote"

include(":app")
include(":core")
include(":protocol-samsung")
include(":protocol-firetv")
include(":protocol-roku")
include(":protocol-apple")
