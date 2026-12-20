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

// Keeps the Kotlin Gradle plugin on the settings classpath so project convention
// plugins resolve one shared copy without applying it in the root project.
plugins {
    id("gradle-tapi-mcp.kotlin-plugin-classpath")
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

include("server")
include("mcp-toolkit")
include("build-output")
include("build-outcome")
include("dependency-sources-core")
include("dependency-sources-mcp")
include("resolution-model")
