plugins {
    id("gradle-tapi-mcp.kotlin-conventions")
}

dependencies {
    api(project(":dependency-sources-core"))
    api(project(":mcp-toolkit"))
    // Tooling API types only (ProjectConnection in the access bridge). MCP SDK stays in the server application.
    implementation(libs.gradle.tooling.api)
}
