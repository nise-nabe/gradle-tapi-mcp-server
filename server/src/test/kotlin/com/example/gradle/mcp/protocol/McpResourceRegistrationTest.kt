package com.example.gradle.mcp.protocol

import com.example.gradle.mcp.DefaultGradleMcpRuntime
import com.example.gradle.mcp.build.BuildExecutionManager
import com.example.gradle.mcp.build.registerBuildTools
import com.example.gradle.mcp.cache.registerCacheTools
import com.example.gradle.mcp.connection.GradleConnectionManager
import com.example.gradle.mcp.connection.registerConnectionTools
import com.example.gradle.mcp.connection.registerJavaRuntimeTools
import com.example.gradle.mcp.dependency.registerDependencySourceTools
import com.example.gradle.mcp.model.registerModelTools
import com.example.gradle.mcp.model.resolution.registerDependencyResolutionTools
import com.example.gradle.mcp.support.seedNoopConnections
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class McpResourceRegistrationTest {
    @Test
    fun `registers five Phase 1 templates and concrete snapshots for connected projects`(
        @TempDir project: File,
    ) {
        registeredMcpToolNames.clear()
        registeredMcpResourceTemplateUris.clear()
        val connectionManager = GradleConnectionManager().also { it.seedNoopConnections(project) }
        val runtime = DefaultGradleMcpRuntime(connectionManager, BuildExecutionManager(connectionManager))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val server = resourceEnabledServer()
        try {
            with(runtime) {
                server.registerConnectionTools(scope)
                server.registerJavaRuntimeTools(scope)
                server.registerCacheTools(scope)
                server.registerModelTools(scope)
                server.registerDependencyResolutionTools(scope)
                server.registerBuildTools(scope)
                server.registerDependencySourceTools(scope)
                server.registerGradleTapiResources()
            }

            val templateUris = GradleTapiResourceTemplates.all.map { it.uriTemplate }
            registeredMcpResourceTemplateUris.toList().sorted() shouldBe templateUris.sorted()
            server.resourceTemplates.map { it.uriTemplate }.sorted() shouldBe templateUris.sorted()
            server.resourceTemplates.map { it.mimeType }.distinct() shouldBe
                listOf(GradleTapiResourceUri.JSON_MIME_TYPE)
            server.resourceTemplates.shouldHaveSize(5)
            registeredMcpToolNames.toSet().shouldHaveSize(24)

            val listedUris = server.resources.keys.sorted()
            val expectedConcrete = GradleTapiResourceTemplates.concreteResources(project.canonicalFile)
                .map { it.uri }
                .sorted()
            listedUris shouldContainExactly expectedConcrete
            expectedConcrete.shouldHaveSize(4)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `every registered tool declares annotations`(@TempDir project: File) {
        registeredMcpToolNames.clear()
        val connectionManager = GradleConnectionManager().also { it.seedNoopConnections(project) }
        val runtime = DefaultGradleMcpRuntime(connectionManager, BuildExecutionManager(connectionManager))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val server = resourceEnabledServer()
        try {
            with(runtime) {
                server.registerConnectionTools(scope)
                server.registerJavaRuntimeTools(scope)
                server.registerCacheTools(scope)
                server.registerModelTools(scope)
                server.registerDependencyResolutionTools(scope)
                server.registerBuildTools(scope)
                server.registerDependencySourceTools(scope)
            }

            server.tools.keys.sorted() shouldBe allMcpToolSpecs().map { it.name }.sorted()
            server.tools.values.forEach { registered ->
                registered.tool.annotations.shouldNotBeNull()
            }
            server.tools.getValue("gradle_run_tasks").tool.annotations.shouldNotBeNull()
                .readOnlyHint shouldBe false
            server.tools.getValue("gradle_list_builds").tool.annotations.shouldNotBeNull()
                .readOnlyHint shouldBe true

            // Tools that can execute Gradle tasks (prepareTasks, javaToolchains,
            // properties, dry-run builds) must not advertise readOnlyHint.
            val taskExecutingTools = listOf(
                "gradle_get_project_overview",
                "gradle_get_gradle_build",
                "gradle_get_project_model",
                "gradle_get_build_invocations",
                "gradle_get_project_publications",
                "gradle_get_help",
                "gradle_get_dependency_resolution",
                "gradle_get_java_runtimes",
                "gradle_get_build_cache_status",
                "gradle_get_task_execution_plan",
            )
            taskExecutingTools.forEach { toolName ->
                val annotations = server.tools.getValue(toolName).tool.annotations.shouldNotBeNull()
                annotations.readOnlyHint shouldBe false
                annotations.destructiveHint shouldBe true
            }

            server.tools.getValue("gradle_index_dependency_sources").tool.annotations.shouldNotBeNull().apply {
                readOnlyHint shouldBe false
                destructiveHint shouldBe true
                idempotentHint shouldBe false
                openWorldHint shouldBe true
            }
            listOf("gradle_cancel_build", "gradle_disconnect").forEach { toolName ->
                val annotations = server.tools.getValue(toolName).tool.annotations.shouldNotBeNull()
                annotations.readOnlyHint shouldBe false
                annotations.destructiveHint shouldBe true
                annotations.idempotentHint shouldBe true
                annotations.openWorldHint shouldBe false
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `resources list is empty when no project is connected`() {
        registeredMcpResourceTemplateUris.clear()
        val connectionManager = GradleConnectionManager()
        val runtime = DefaultGradleMcpRuntime(connectionManager, BuildExecutionManager(connectionManager))
        val server = resourceEnabledServer()
        with(runtime) {
            server.registerGradleTapiResources()
        }

        server.resourceTemplates.shouldHaveSize(5)
        server.resources.keys.shouldBeEmpty()
    }

    private fun resourceEnabledServer(): Server =
        Server(
            serverInfo = Implementation(name = "test", version = "test"),
            options = ServerOptions(
                capabilities = ServerCapabilities(
                    tools = ServerCapabilities.Tools(),
                    logging = ServerCapabilities.Logging,
                    resources = ServerCapabilities.Resources(
                        subscribe = false,
                        listChanged = false,
                    ),
                ),
                resourceTemplateMatcherFactory = QueryStrippingPathSegmentMatcher.factory,
            ),
        )
}
