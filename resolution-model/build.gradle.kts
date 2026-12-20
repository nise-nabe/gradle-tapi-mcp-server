plugins {
    id("gradle-tapi-mcp.java-library-conventions")
}

dependencies {
    compileOnly(gradleApi())
}

testing {
    suites {
        @Suppress("UnstableApiUsage")
        getByName<JvmTestSuite>("test") {
            dependencies {
                implementation(gradleApi())
            }
        }
    }
}

tasks.jar {
    archiveBaseName.set("resolution-model")
}
