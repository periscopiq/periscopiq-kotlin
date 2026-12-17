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

rootProject.name = "periscopiq-android-sample"
include(":app")

// Consume this checkout before the first Maven Central publication.
if (providers.gradleProperty("usePublishedSdk").orNull != "true") {
    includeBuild("..") {
        dependencySubstitution {
            substitute(module("com.periscopiq:android-sdk")).using(project(":"))
        }
    }
}
