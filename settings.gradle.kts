rootProject.name = "gradle-tapi-mcp-server"

pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
        maven {
            url = uri("https://repo.gradle.org/gradle/libs-releases")
        }
    }
}

include("mcp-toolkit")
include("build-output")
include("build-outcome")
include("dependency-sources-core")
include("dependency-sources-mcp")
include("resolution-model")
