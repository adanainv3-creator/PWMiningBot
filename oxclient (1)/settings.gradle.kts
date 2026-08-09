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
        maven { url = uri("https://repo.opencollab.dev/main/") }
        maven { url = uri("https://repo.opencollab.dev/snapshot/") }
        maven { url = uri("https://jitpack.io") }
    }
}

rootProject.name = "RubidiumClient"
include(":app")
