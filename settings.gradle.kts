rootProject.name = "gradle-tapi-mcp-server"

pluginManagement {
    includeBuild("build-logic")
    repositories {
        gradlePluginPortal {
            content {
                includeGroupByRegex("org\\.jetbrains\\.kotlin(\\..*)?")
            }
        }
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        exclusiveContent {
            forRepository {
                maven {
                    url = uri("https://repo.gradle.org/gradle/libs-releases")
                }
            }
            filter {
                includeGroup("org.gradle")
            }
        }
        mavenCentral()
    }
}

include("mcp-toolkit")
include("build-output")
include("build-outcome")
include("dependency-sources-core")
include("dependency-sources-mcp")
include("resolution-model")
