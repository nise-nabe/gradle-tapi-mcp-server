plugins {
    id("gradle-tapi-mcp.kotlin-conventions")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    implementation(project(":mcp-toolkit"))
    implementation(project(":build-output"))
    implementation(libs.gradle.tooling.api)
    implementation(libs.kotlinx.serialization.json)
}

testing {
    suites {
        @Suppress("UnstableApiUsage")
        getByName<JvmTestSuite>("test") {
            dependencies {
                implementation(libs.groovy)
                implementation(libs.groovy.json)
            }
        }
    }
}
