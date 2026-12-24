plugins {
    id("gradle-tapi-mcp.kotlin-conventions")
    alias(libs.plugins.kotlin.serialization)
    application
}

version = "0.18.5"

val resolutionModelEmbed = configurations.create("resolutionModelEmbed") {
    isCanBeConsumed = false
    isCanBeResolved = true
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
        attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
        attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 17)
    }
}

dependencies {
    implementation(libs.mcp.kotlin.server)
    implementation(libs.ktor.server.cio)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.gradle.tooling.api)
    implementation(libs.kotlin.logging)
    implementation(project(":mcp-toolkit"))
    implementation(project(":build-output"))
    implementation(project(":build-outcome"))
    implementation(project(":dependency-sources-mcp"))
    implementation(project(":resolution-model"))
    runtimeOnly(libs.slf4j.simple)
    resolutionModelEmbed(project(":resolution-model"))
}

tasks.processResources {
    from(resolutionModelEmbed) {
        into("META-INF/mcp")
        rename { "resolution-model.jar" }
    }
}

application {
    mainClass = "com.example.gradle.mcp.GradleTapiMcpServerLauncher"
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

configurations.named("runtimeClasspath") {
    // ktor-server-core pulls both in transitively, but this server uses
    // neither: kotlinx.serialization generates serializers at compile time
    // (no kotlin-reflect), and the engine is configured in code rather than
    // through HOCON files (no typesafe config). Together they are ~20% of
    // the fat jar. The launcher smoke tests exercise the fat jar over stdio
    // and streamable HTTP, including a real tool call, so a wrong exclusion
    // fails the build.
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-reflect")
    exclude(group = "com.typesafe", module = "config")
}

tasks.jar {
    archiveBaseName.set("gradle-tapi-mcp-server")
    manifest {
        attributes(
            "Main-Class" to "com.example.gradle.mcp.GradleTapiMcpServerLauncher",
            "Implementation-Version" to project.version,
        )
    }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    val runtimeClasspath = configurations.named("runtimeClasspath")
    from(runtimeClasspath.map { classpath ->
        classpath.map { file -> if (file.isDirectory) file else zipTree(file) }
    })
}

tasks.withType<Test>().configureEach {
    // Forked test JVMs inherit the environment of the process that launched the
    // Gradle daemon. When this build runs under the MCP server (or any shell with
    // GRADLE_PROJECT_DIR set), the variable leaks into tests and
    // ProjectDirectoryResolver.workspaceFromEnvironment() resolves the host
    // workspace instead of @TempDir fixtures. An empty value reads as unset
    // (the resolver rejects blank values), without enumerating the parent
    // environment, which is not allowed under isolated projects.
    // GRADLE_TAPI_TOOLS is cleared the same way: a blank value is unset, so
    // tests keep the default full tool set.
    environment("GRADLE_PROJECT_DIR", "")
    environment("GRADLE_TAPI_TOOLS", "")
}

tasks.named<Test>("test") {
    filter {
        excludeTestsMatching("com.example.gradle.mcp.GradleTapiMcpServerLauncherSmokeTest")
        excludeTestsMatching("com.example.gradle.mcp.build.TestRetryGradleIntegrationTest")
        excludeTestsMatching("com.example.gradle.mcp.model.resolution.DependencyResolutionGradleIntegrationTest")
    }
}

val testRetryIntegrationTest = tasks.register<Test>("testRetryIntegrationTest") {
    description = "Runs the Gradle test-retry Tooling API integration test."
    group = "verification"
    val testSuite = testing.suites.getByName<JvmTestSuite>("test")
    testClassesDirs = testSuite.sources.output.classesDirs
    classpath = files(testSuite.sources.runtimeClasspath)
    useJUnitPlatform()
    filter {
        includeTestsMatching("com.example.gradle.mcp.build.TestRetryGradleIntegrationTest")
    }
    dependsOn(tasks.named("testClasses"))
}

val dependencyResolutionIntegrationTest = tasks.register<Test>("dependencyResolutionIntegrationTest") {
    description = "Runs the dependency-resolution Tooling API integration test."
    group = "verification"
    val testSuite = testing.suites.getByName<JvmTestSuite>("test")
    testClassesDirs = testSuite.sources.output.classesDirs
    classpath = files(testSuite.sources.runtimeClasspath)
    useJUnitPlatform()
    filter {
        includeTestsMatching("com.example.gradle.mcp.model.resolution.DependencyResolutionGradleIntegrationTest")
    }
    dependsOn(tasks.named("testClasses"))
}

val launcherSmokeTest = tasks.register<Test>("launcherSmokeTest") {
    description = "Runs the fat-jar launcher smoke test against the assembled jar."
    group = "verification"
    val testSuite = testing.suites.getByName<JvmTestSuite>("test")
    testClassesDirs = testSuite.sources.output.classesDirs
    classpath = files(testSuite.sources.runtimeClasspath)
    useJUnitPlatform()
    filter {
        includeTestsMatching("com.example.gradle.mcp.GradleTapiMcpServerLauncherSmokeTest")
    }
    val launcherJar = tasks.jar.flatMap { it.archiveFile }
    inputs.file(launcherJar)
    doFirst {
        systemProperty("gradle.tapi.mcp.launcherJar", launcherJar.get().asFile.absolutePath)
    }
}

tasks.check {
    dependsOn(launcherSmokeTest)
    dependsOn(testRetryIntegrationTest)
    dependsOn(dependencyResolutionIntegrationTest)
}

