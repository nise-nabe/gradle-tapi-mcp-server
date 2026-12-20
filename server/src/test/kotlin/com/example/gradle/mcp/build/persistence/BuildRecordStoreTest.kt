package com.example.gradle.mcp.build.persistence

import com.example.gradle.mcp.support.appendStdoutForTests
import com.example.gradle.mcp.support.appendStderrForTests
import com.example.gradle.mcp.build.BuildKind
import com.example.gradle.mcp.build.BuildProblemSnapshot
import com.example.gradle.mcp.build.FailedTestSnapshot
import com.example.gradle.mcp.build.ProgressEventTypes
import com.example.gradle.mcp.build.TestRunSelection
import com.example.gradle.mcp.build.BuildProgressTracker
import com.example.gradle.mcp.build.BuildRecord
import com.example.gradle.mcp.support.TEST_ISO_FINISH
import com.example.gradle.mcp.support.gradleBuildResult
import com.example.gradle.mcp.support.loadAssembledStatus
import com.example.gradle.mcp.support.mcpBuildResult
import com.example.gradle.mcp.support.failedTracker
import com.example.gradle.mcp.support.succeededBuildRecord
import com.example.gradle.mcp.support.succeededTracker
import com.example.gradle.mcp.support.testBuildRecord
import com.example.gradle.mcp.support.writeDiskFile
import com.example.gradle.mcp.support.writeGradleResultToDisk
import com.example.gradle.mcp.support.writeMcpResultToDisk
import com.example.gradle.mcp.build.CapturingStreams
import com.example.gradle.mcp.model.OutputLimitOptions
import com.example.gradle.mcp.protocol.ProgressResponseOptions
import com.example.gradle.mcp.protocol.decodeMcpJson
import com.example.gradle.mcp.protocol.encodeMcpJson
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.time.Instant
import org.junit.jupiter.api.Assumptions.assumeTrue

class BuildRecordStoreTest {
    private val store = BuildRecordStore()

    @Test
    fun `launcherArguments writes stable metadata property and init script`(@TempDir projectDir: File) {
        val metadataFile = McpBuildRecordPaths.launcherMetadataFile(projectDir, "build-1").shouldNotBeNull()
        val args = store.launcherArguments(projectDir, "build-1", listOf("build"))

        args shouldContain "-Pmcp.launcherMetadata=${metadataFile.absolutePath}"
        args.any { it.startsWith("-Pmcp.ccInitScript=") } shouldBe true
        args shouldContain "--init-script"
        args.last().shouldContain("mcp-build-recorder")

        metadataFile.isFile shouldBe true
        val metadata = decodeMcpJson<McpBuildLauncherMetadata>(metadataFile.readText(StandardCharsets.UTF_8))
        metadata.buildId shouldBe "build-1"
        metadata.recordDir shouldBe File(projectDir, ".gradle/mcp-builds/build-1").canonicalFile.path

        val recordDir = store.recordDirectory(projectDir, "build-1").shouldNotBeNull()
        val gradleResult = store.readGradleResult(recordDir).shouldNotBeNull()
        gradleResult.status shouldBe "running"
        gradleResult.taskNames shouldBe listOf("build")
        File(recordDir, McpBuildRecordPaths.PROBLEMS_REPORT_BASELINE_FILE).isFile shouldBe true
    }

    @Test
    fun `launcher metadata is unique per build id`(@TempDir projectDir: File) {
        store.launcherArguments(projectDir, "build-1", listOf("build"))
        val firstMetadataFile = McpBuildRecordPaths.launcherMetadataFile(projectDir, "build-1").shouldNotBeNull()

        store.launcherArguments(projectDir, "build-2", listOf("test"))
        val secondMetadataFile = McpBuildRecordPaths.launcherMetadataFile(projectDir, "build-2").shouldNotBeNull()

        secondMetadataFile.parentFile.name shouldBe "_launcher"
        (secondMetadataFile.absolutePath != firstMetadataFile.absolutePath) shouldBe true
        decodeMcpJson<McpBuildLauncherMetadata>(firstMetadataFile.readText(StandardCharsets.UTF_8)).buildId shouldBe "build-1"
        decodeMcpJson<McpBuildLauncherMetadata>(secondMetadataFile.readText(StandardCharsets.UTF_8)).buildId shouldBe "build-2"
    }

    @Test
    fun `launcherArguments does not overwrite existing terminal gradle result on retry`(@TempDir projectDir: File) {
        val buildId = "fallback-terminal"
        store.writeGradleResultToDisk(
            projectDir,
            buildId,
            gradleBuildResult(
                buildId = buildId,
                status = BuildProgressTracker.STATUS_FAILED,
                startedAt = "2026-06-14T10:00:00Z",
                finishedAt = "2026-06-14T10:01:00Z",
                taskNames = listOf(":app:test"),
                failure = "Execution failed for task ':app:test'.",
            ),
        )
        store.writeDiskFile(
            projectDir,
            buildId,
            McpBuildRecordPaths.EVENTS_FILE,
            """{"ts":"2026-06-14T10:00:01Z","type":"START","displayName":"Gradle tasks: :app:test"}""" + "\n",
        )

        // The TestLauncher → BuildLauncher fallback prepares launcher metadata a
        // second time for the same buildId; the persisted terminal result and
        // the event log must survive, while launcher metadata is refreshed.
        val args = store.launcherArguments(projectDir, buildId, listOf(":app:test"))

        McpBuildRecordPaths.launcherMetadataFile(projectDir, buildId).shouldNotBeNull().isFile shouldBe true
        args.any { it.startsWith("-Pmcp.launcherMetadata=") } shouldBe true

        val recordDir = store.recordDirectory(projectDir, buildId).shouldNotBeNull()
        store.readGradleResult(recordDir).shouldNotBeNull().apply {
            status shouldBe BuildProgressTracker.STATUS_FAILED
            startedAt shouldBe "2026-06-14T10:00:00Z"
            finishedAt shouldBe "2026-06-14T10:01:00Z"
            failure shouldBe "Execution failed for task ':app:test'."
        }
        val events = store.readEvents(recordDir)
        events.size shouldBe 1
        events.single().eventType shouldBe ProgressEventTypes.START
    }

    @Test
    fun `launcherArguments keeps original running state and single START event on retry`(@TempDir projectDir: File) {
        val buildId = "fallback-running"
        store.launcherArguments(projectDir, buildId, listOf(":app:test"))
        val recordDir = store.recordDirectory(projectDir, buildId).shouldNotBeNull()
        val initial = store.readGradleResult(recordDir).shouldNotBeNull()
        initial.status shouldBe BuildProgressTracker.STATUS_RUNNING

        // A second prepare for the same buildId must not reset startedAt or
        // append a duplicate START event.
        store.launcherArguments(projectDir, buildId, listOf(":app:test"))

        store.readGradleResult(recordDir).shouldNotBeNull().apply {
            status shouldBe BuildProgressTracker.STATUS_RUNNING
            startedAt shouldBe initial.startedAt
        }
        val events = store.readEvents(recordDir)
        events.size shouldBe 1
        events.single().eventType shouldBe ProgressEventTypes.START
        val baseline = File(recordDir, McpBuildRecordPaths.PROBLEMS_REPORT_BASELINE_FILE).readText()
        File(projectDir, "build/reports/problems/problems-report.html").apply {
            parentFile.mkdirs()
            writeText("<html></html>")
        }
        store.launcherArguments(projectDir, buildId, listOf(":app:test"))
        File(recordDir, McpBuildRecordPaths.PROBLEMS_REPORT_BASELINE_FILE).readText() shouldBe baseline
    }

    @Test
    fun `file value cache evicts only the least recently used entry`(@TempDir projectDir: File) {
        val store = BuildRecordStore(maxCachedFiles = 2)
        val dirs = listOf("lru-a", "lru-b", "lru-c").map { buildId ->
            store.writeGradleResultToDisk(
                projectDir,
                buildId,
                gradleBuildResult(buildId = buildId, status = BuildProgressTracker.STATUS_SUCCEEDED),
            )
            store.recordDirectory(projectDir, buildId).shouldNotBeNull()
        }
        val paths = dirs.map {
            File(it, McpBuildRecordPaths.GRADLE_RESULT_FILE).toPath().toAbsolutePath().normalize()
        }

        store.readGradleResult(dirs[0])
        store.readGradleResult(dirs[1])
        // Refresh the first entry so the second becomes the eldest.
        store.readGradleResult(dirs[0])
        store.cachedFileValuePaths() shouldBe setOf(paths[0], paths[1])

        store.readGradleResult(dirs[2])
        store.cachedFileValuePaths() shouldBe setOf(paths[0], paths[2])
    }

    @Test
    fun `event log cache evicts only the least recently used entry`(@TempDir projectDir: File) {
        val store = BuildRecordStore(maxCachedFiles = 2)
        val dirs = listOf("lru-ea", "lru-eb", "lru-ec").map { buildId ->
            store.writeDiskFile(
                projectDir,
                buildId,
                McpBuildRecordPaths.EVENTS_FILE,
                """{"ts":"2026-06-14T10:00:01Z","type":"START","displayName":"Gradle build"}""" + "\n",
            )
            store.recordDirectory(projectDir, buildId).shouldNotBeNull()
        }
        val paths = dirs.map {
            File(it, McpBuildRecordPaths.EVENTS_FILE).toPath().toAbsolutePath().normalize()
        }

        store.readEvents(dirs[0])
        store.readEvents(dirs[1])
        store.readEvents(dirs[0])
        store.cachedEventLogPaths() shouldBe setOf(paths[0], paths[1])

        store.readEvents(dirs[2])
        store.cachedEventLogPaths() shouldBe setOf(paths[0], paths[2])
    }

    @Test
    fun `readEvents returns appended lines across incremental reads`(@TempDir projectDir: File) {
        val buildId = "incremental-events"
        store.launcherArguments(projectDir, buildId, listOf(":app:test"))
        val recordDir = store.recordDirectory(projectDir, buildId).shouldNotBeNull()
        val eventsFile = File(recordDir, McpBuildRecordPaths.EVENTS_FILE)

        store.readEvents(recordDir).size shouldBe 1

        eventsFile.appendText(
            """{"ts":"2026-06-14T10:00:02Z","type":"TASK_SUCCESS","displayName":":app:test"}""" + "\n",
            StandardCharsets.UTF_8,
        )
        val grown = store.readEvents(recordDir)
        grown.size shouldBe 2
        grown.last().eventType shouldBe ProgressEventTypes.TASK_SUCCESS

        // A torn tail (no trailing newline yet) still surfaces in results while
        // remaining unconsumed so its completed form is parsed on the next read.
        eventsFile.appendText(
            """{"ts":"2026-06-14T10:00:03Z","type":"BUILD_FINISHED","status":"success"}""",
            StandardCharsets.UTF_8,
        )
        val withTail = store.readEvents(recordDir)
        withTail.size shouldBe 3
        withTail.last().eventType shouldBe ProgressEventTypes.BUILD_FINISHED
        store.readEvents(recordDir).size shouldBe 3
    }

    @Test
    fun `readEvents parses event lines spanning the read chunk boundary`(@TempDir projectDir: File) {
        val buildId = "chunk-boundary-events"
        store.launcherArguments(projectDir, buildId, listOf(":app:test"))
        val recordDir = store.recordDirectory(projectDir, buildId).shouldNotBeNull()
        val eventsFile = File(recordDir, McpBuildRecordPaths.EVENTS_FILE)

        store.readEvents(recordDir).size shouldBe 1

        // Pad displayName so this line's newline lands past the 64 KiB read
        // chunk, splitting the event across multiple chunk reads.
        val padding = "x".repeat(70 * 1024)
        eventsFile.appendText(
            """{"ts":"2026-06-14T10:00:02Z","type":"TASK_SUCCESS","displayName":"$padding"}""" + "\n" +
                """{"ts":"2026-06-14T10:00:03Z","type":"BUILD_FINISHED","status":"success"}""" + "\n",
            StandardCharsets.UTF_8,
        )
        val events = store.readEvents(recordDir)
        events.size shouldBe 3
        events[1].eventType shouldBe ProgressEventTypes.TASK_SUCCESS
        events[1].displayName shouldBe padding
        events[2].eventType shouldBe ProgressEventTypes.BUILD_FINISHED

        // The committed offset covers both appended lines, so a cached
        // re-read returns the same events.
        store.readEvents(recordDir).size shouldBe 3
    }

    @Test
    fun `readEvents re-reads a replaced events file`(@TempDir projectDir: File) {
        val buildId = "replaced-events"
        store.launcherArguments(projectDir, buildId, listOf(":app:test"))
        val recordDir = store.recordDirectory(projectDir, buildId).shouldNotBeNull()
        val eventsFile = File(recordDir, McpBuildRecordPaths.EVENTS_FILE)

        store.readEvents(recordDir).size shouldBe 1

        // Replacing the file wholesale (not appending) must not reuse the
        // committed prefix from the previous inode.
        eventsFile.writeText(
            """{"ts":"2026-06-14T10:00:02Z","type":"TASK_FAIL","displayName":":app:test"}""" + "\n" +
                """{"ts":"2026-06-14T10:00:03Z","type":"BUILD_FINISHED","status":"failed"}""" + "\n",
            StandardCharsets.UTF_8,
        )
        val events = store.readEvents(recordDir)
        events.size shouldBe 2
        events.map { it.eventType } shouldBe listOf(
            ProgressEventTypes.TASK_FAIL,
            ProgressEventTypes.BUILD_FINISHED,
        )
    }

    @Test
    fun `readMcpResult reconstructs method selection from persisted flat fields`(@TempDir projectDir: File) {
        val record = succeededBuildRecord(projectDir, "method-selection-build").copy(
            kind = BuildKind.TESTS,
            tasks = listOf(":app:test"),
            selection = TestRunSelection.Methods(
                methods = mapOf("com.example.FooTest" to listOf("method1")),
                taskPath = ":app:test",
            ),
        )
        store.writeMcpResult(record, record.progressTracker.snapshot())

        val mcpResult = store.readMcpResult(
            store.recordDirectory(projectDir, "method-selection-build").shouldNotBeNull(),
        ).shouldNotBeNull()

        mcpResult.testClasses shouldBe listOf("com.example.FooTest")
        mcpResult.testMethods shouldBe mapOf("com.example.FooTest" to listOf("method1"))
        mcpResult.selection shouldBe TestRunSelection.Methods(
            methods = mapOf("com.example.FooTest" to listOf("method1")),
            taskPath = ":app:test",
        )

        val json = File(
            store.recordDirectory(projectDir, "method-selection-build").shouldNotBeNull(),
            McpBuildRecordPaths.MCP_RESULT_FILE,
        ).readText(StandardCharsets.UTF_8)
        json.shouldContain("\"testMethods\"")
        json.contains("\"selection\"") shouldBe false
    }

    @Test
    fun `writeMcpResult persists taskPathInferred`(@TempDir projectDir: File) {
        val record = succeededBuildRecord(projectDir, "inferred-test-build").copy(
            kind = BuildKind.TESTS,
            tasks = listOf(":app:test"),
            selection = TestRunSelection.Classes(
                classes = listOf("com.example.app.FooTest"),
                taskPath = ":app:test",
            ),
        ).apply { taskPathInferred = true }
        store.writeMcpResult(record, record.progressTracker.snapshot())

        val mcpResult = store.readMcpResult(
            store.recordDirectory(projectDir, "inferred-test-build").shouldNotBeNull(),
        ).shouldNotBeNull()

        mcpResult.taskPathInferred shouldBe true
        mcpResult.taskPath shouldBe ":app:test"
    }

    @Test
    fun `writeMcpResult persists result and logs`(@TempDir projectDir: File) {
        val record = succeededBuildRecord(projectDir, "persisted-build")
        store.writeMcpResult(record, record.progressTracker.snapshot())

        val recordDir = store.recordDirectory(projectDir, "persisted-build").shouldNotBeNull()
        store.readMcpResult(recordDir).shouldNotBeNull().apply {
            buildId shouldBe "persisted-build"
            status shouldBe BuildProgressTracker.STATUS_SUCCEEDED
            outcome shouldBe "SUCCESS"
            stdoutTotalChars shouldBe "BUILD SUCCESSFUL in 1s\n".length
        }
        File(recordDir, McpBuildRecordPaths.STDOUT_LOG).readText(StandardCharsets.UTF_8) shouldBe
            "BUILD SUCCESSFUL in 1s\n"
    }

    @Test
    fun `writeMcpResult overwrites existing files without leaving temp files`(@TempDir projectDir: File) {
        val record = succeededBuildRecord(projectDir, "rewrite-build")
        store.writeMcpResult(record, record.progressTracker.snapshot())
        // Second write exercises the target-exists move path.
        store.writeMcpResult(record, record.progressTracker.snapshot())

        val recordDir = store.recordDirectory(projectDir, "rewrite-build").shouldNotBeNull()
        store.readMcpResult(recordDir).shouldNotBeNull().apply {
            buildId shouldBe "rewrite-build"
            status shouldBe BuildProgressTracker.STATUS_SUCCEEDED
        }
        val tempFiles = recordDir.listFiles { _, name -> name.endsWith(".tmp") }?.toList().orEmpty()
        tempFiles shouldBe emptyList()
    }

    @Test
    fun `writeMcpResult merges liveProblems into persisted problems`(@TempDir projectDir: File) {
        val record = testBuildRecord(
            id = "live-problems-build",
            tracker = failedTracker(message = "Execution failed for task ':compileKotlin'."),
            projectDirectory = projectDir.absolutePath,
        ) {
            finishedAt = Instant.parse(TEST_ISO_FINISH)
        }
        val progress = record.progressTracker.snapshot().copy(
            liveProblems = listOf(
                BuildProblemSnapshot(
                    label = "Kotlin compiler error",
                    details = "No parameter with name 'routeMatch'",
                    severity = "error",
                ),
            ),
        )
        store.writeMcpResult(record, progress)

        val mcpResult = store.readMcpResult(
            store.recordDirectory(projectDir, "live-problems-build").shouldNotBeNull(),
        ).shouldNotBeNull()

        mcpResult.problems.single().label shouldBe "Kotlin compiler error"
        mcpResult.problems.single().details shouldBe "No parameter with name 'routeMatch'"
    }

    @Test
    fun `writeMcpResult prefers gradle succeeded when memory failed without task failures`(@TempDir projectDir: File) {
        store.writeGradleResultToDisk(
            projectDir,
            "recorder-failure",
            gradleBuildResult(
                buildId = "recorder-failure",
                status = BuildProgressTracker.STATUS_SUCCEEDED,
                finishedAt = TEST_ISO_FINISH,
            ),
        )
        val record = testBuildRecord(
            id = "recorder-failure",
            tracker = failedTracker(message = "Could not execute build using connection"),
            streams = CapturingStreams().also {
                it.appendStdoutForTests(
                    "BUILD SUCCESSFUL in 1s\n67 actionable tasks: 46 executed, 21 up-to-date\n",
                )
            },
            projectDirectory = projectDir.absolutePath,
        ) {
            finishedAt = Instant.parse(TEST_ISO_FINISH)
            errorMessage = "Could not execute build using connection"
        }

        store.writeMcpResult(record, record.progressTracker.snapshot())

        store.readMcpResult(
            store.recordDirectory(projectDir, "recorder-failure").shouldNotBeNull(),
        ).shouldNotBeNull().apply {
            status shouldBe BuildProgressTracker.STATUS_SUCCEEDED
            outcome shouldBe "SUCCESS"
            error.shouldBeNull()
        }
    }

    @Test
    fun `writeMcpResult keeps failed when gradle succeeded but stdout reports BUILD FAILED`(@TempDir projectDir: File) {
        val buildId = "service-close-failure"
        store.writeGradleResultToDisk(
            projectDir,
            buildId,
            gradleBuildResult(
                buildId = buildId,
                status = BuildProgressTracker.STATUS_SUCCEEDED,
                finishedAt = TEST_ISO_FINISH,
            ),
        )
        val serviceFailure = "Failed to stop service 'cleanup'."
        val record = testBuildRecord(
            id = buildId,
            tracker = failedTracker(message = serviceFailure),
            streams = CapturingStreams().also {
                it.appendStdoutForTests("> Task :app:build\n3 actionable tasks: 3 executed\n")
                it.appendStderrForTests(
                    "FAILURE: Build failed with an exception.\n\n* What went wrong:\n" +
                        "$serviceFailure\n\nBUILD FAILED in 1s\n",
                )
            },
            projectDirectory = projectDir.absolutePath,
        ) {
            finishedAt = Instant.parse(TEST_ISO_FINISH)
            errorMessage = serviceFailure
        }

        store.writeMcpResult(record, record.progressTracker.snapshot())

        store.readMcpResult(
            store.recordDirectory(projectDir, buildId).shouldNotBeNull(),
        ).shouldNotBeNull().apply {
            status shouldBe BuildProgressTracker.STATUS_FAILED
            outcome shouldBe "FAILED"
            error shouldBe serviceFailure
            failedTaskCount shouldBe 0
        }
        val status = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()
        status["status"] shouldBe BuildProgressTracker.STATUS_FAILED
        status["outcome"] shouldBe "FAILED"
        status["error"] shouldBe serviceFailure
        (status["buildSummary"] as Map<*, *>)["resultLine"] shouldBe "BUILD FAILED in 1s"
        store.loadListSummary(projectDir, buildId).shouldNotBeNull().apply {
            this.status shouldBe BuildProgressTracker.STATUS_FAILED
            outcome shouldBe "FAILED"
        }
    }

    @Test
    fun `writeMcpResult prefers gradle failure message when memory succeeded`(@TempDir projectDir: File) {
        store.writeGradleResultToDisk(
            projectDir,
            "gradle-failed",
            gradleBuildResult(
                buildId = "gradle-failed",
                status = BuildProgressTracker.STATUS_FAILED,
                finishedAt = TEST_ISO_FINISH,
                failure = "Execution failed for task ':app:compileJava'.",
            ),
        )
        val record = testBuildRecord(
            id = "gradle-failed",
            tracker = succeededTracker(),
            projectDirectory = projectDir.absolutePath,
        ) {
            finishedAt = Instant.parse(TEST_ISO_FINISH)
        }

        store.writeMcpResult(record, record.progressTracker.snapshot())

        store.readMcpResult(
            store.recordDirectory(projectDir, "gradle-failed").shouldNotBeNull(),
        ).shouldNotBeNull().apply {
            status shouldBe BuildProgressTracker.STATUS_FAILED
            outcome shouldBe "FAILED"
            error shouldBe "Execution failed for task ':app:compileJava'."
        }
    }

    @Test
    fun `loadStatus merges gradle and mcp results`(@TempDir projectDir: File) {
        val buildId = "merged-build"
        val recordDir = store.recordDirectory(projectDir, buildId).shouldNotBeNull()
        recordDir.mkdirs()
        File(recordDir, McpBuildRecordPaths.GRADLE_RESULT_FILE).writeText(
            encodeMcpJson(
                GradleBuildResult(
                    buildId = buildId,
                    status = "succeeded",
                    startedAt = "2026-06-14T10:00:00Z",
                    finishedAt = "2026-06-14T10:01:00Z",
                ),
            ),
            StandardCharsets.UTF_8,
        )
        store.writeMcpResultFiles(
            recordDir = recordDir,
            result = McpBuildResult(
                buildId = buildId,
                kind = "tasks",
                tasks = listOf("build"),
                testClasses = emptyList(),
                projectDirectory = projectDir.absolutePath,
                startedAt = "2026-06-14T10:00:00Z",
                finishedAt = "2026-06-14T10:01:00Z",
                status = "succeeded",
                outcome = "SUCCESS",
                buildSummary = mapOf("resultLine" to "BUILD SUCCESSFUL in 1s"),
            ),
            stdout = com.example.gradle.mcp.build.CapturedStreamSnapshot("BUILD SUCCESSFUL in 1s\n", 24),
            stderr = com.example.gradle.mcp.build.CapturedStreamSnapshot("", 0),
        )

        val status = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()

        status["status"] shouldBe "succeeded"
        status["outcome"] shouldBe "SUCCESS"
        (status["buildSummary"] as Map<*, *>)["resultLine"] shouldBe "BUILD SUCCESSFUL in 1s"
        status["recordDirectory"] shouldBe recordDir.absolutePath
        status["statusSource"] shouldBe "disk"
    }

    @Test
    fun `loadStatus returns running from gradle result when mcp result is absent`(@TempDir projectDir: File) {
        val buildId = "running-build"
        val recordDir = store.recordDirectory(projectDir, buildId).shouldNotBeNull()
        recordDir.mkdirs()
        File(recordDir, McpBuildRecordPaths.GRADLE_RESULT_FILE).writeText(
            encodeMcpJson(
                GradleBuildResult(
                    buildId = buildId,
                    status = "running",
                    startedAt = "2026-06-14T10:00:00Z",
                    taskNames = listOf("build", "check"),
                ),
            ),
            StandardCharsets.UTF_8,
        )

        val status = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()

        status["status"] shouldBe "running"
        status["finishedAt"].shouldBeNull()
        status["tasks"] shouldBe listOf("build", "check")
        status["statusSource"] shouldBe "disk"
        status["liveProgress"] shouldBe false
        status["progressAvailable"] shouldBe false
        status.containsKey("progress") shouldBe false
    }

    @Test
    fun `loadStatus returns null for missing record directory`(@TempDir projectDir: File) {
        store.loadAssembledStatus(projectDir, "missing", OutputLimitOptions(), ProgressResponseOptions()).shouldBeNull()
    }

    @Test
    fun `loadStatus prefers gradle terminal status over mcp running`(@TempDir projectDir: File) {
        val buildId = "gradle-wins"
        val recordDir = store.recordDirectory(projectDir, buildId).shouldNotBeNull()
        recordDir.mkdirs()
        File(recordDir, McpBuildRecordPaths.GRADLE_RESULT_FILE).writeText(
            encodeMcpJson(
                GradleBuildResult(
                    buildId = buildId,
                    status = "failed",
                    finishedAt = "2026-06-14T10:01:00Z",
                    failure = "Execution failed for task ':app:compileJava'.",
                ),
            ),
            StandardCharsets.UTF_8,
        )
        File(recordDir, McpBuildRecordPaths.MCP_RESULT_FILE).writeText(
            encodeMcpJson(
                McpBuildResult(
                    buildId = buildId,
                    kind = "tasks",
                    tasks = listOf("build"),
                    testClasses = emptyList(),
                    projectDirectory = projectDir.absolutePath,
                    startedAt = "2026-06-14T10:00:00Z",
                    finishedAt = "2026-06-14T10:01:00Z",
                    status = "running",
                ),
            ),
            StandardCharsets.UTF_8,
        )

        val status = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()

        status["status"] shouldBe "failed"
        status["error"] shouldBe "Execution failed for task ':app:compileJava'."
    }

    @Test
    fun `loadStatus derives running progress from events ndjson`(@TempDir projectDir: File) {
        val buildId = "events-build"
        val recordDir = store.recordDirectory(projectDir, buildId).shouldNotBeNull()
        recordDir.mkdirs()
        File(recordDir, McpBuildRecordPaths.GRADLE_RESULT_FILE).writeText(
            encodeMcpJson(
                GradleBuildResult(
                    buildId = buildId,
                    status = "running",
                    startedAt = "2026-06-14T10:00:00Z",
                    taskNames = listOf("build"),
                ),
            ),
            StandardCharsets.UTF_8,
        )
        File(recordDir, McpBuildRecordPaths.EVENTS_FILE).writeText(
            """
            {"ts":"2026-06-14T10:00:01Z","type":"START","displayName":"Gradle tasks: build"}
            {"ts":"2026-06-14T10:00:02Z","type":"TASK_START","displayName":":app:compileJava"}
            {"ts":"2026-06-14T10:00:03Z","type":"TASK_SUCCESS","displayName":":app:compileJava"}
            """.trimIndent() + "\n",
            StandardCharsets.UTF_8,
        )

        val status = store.loadAssembledStatus(
            projectDir,
            buildId,
            OutputLimitOptions(),
            ProgressResponseOptions(includeProgress = true),
        ).shouldNotBeNull()

        status["progressAvailable"] shouldBe true
        val progress = status["progress"] as Map<*, *>
        progress["completedTaskCount"] shouldBe 1
        progress["runningTaskCount"] shouldBe 0
    }

    @Test
    fun `loadStatus derives buildSummary from stdout when mcp result is absent`(@TempDir projectDir: File) {
        val buildId = "gradle-only-terminal"
        val recordDir = store.recordDirectory(projectDir, buildId).shouldNotBeNull()
        recordDir.mkdirs()
        File(recordDir, McpBuildRecordPaths.GRADLE_RESULT_FILE).writeText(
            encodeMcpJson(
                GradleBuildResult(
                    buildId = buildId,
                    status = "succeeded",
                    startedAt = "2026-06-14T10:00:00Z",
                    finishedAt = "2026-06-14T10:01:00Z",
                ),
            ),
            StandardCharsets.UTF_8,
        )
        File(recordDir, McpBuildRecordPaths.STDOUT_LOG).writeText(
            "BUILD SUCCESSFUL in 1s\n",
            StandardCharsets.UTF_8,
        )

        val status = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()

        status["status"] shouldBe "succeeded"
        (status["buildSummary"] as Map<*, *>)["resultLine"] shouldBe "BUILD SUCCESSFUL in 1s"
    }

    @Test
    fun `loadStatus derives running test progress from test events ndjson`(@TempDir projectDir: File) {
        val buildId = "test-events-build"
        store.writeGradleResultToDisk(
            projectDir,
            buildId,
            gradleBuildResult(buildId = buildId, status = "running", taskNames = listOf("test")),
        )
        store.writeDiskFile(
            projectDir,
            buildId,
            McpBuildRecordPaths.EVENTS_FILE,
            """
            {"ts":"2026-06-14T10:00:01Z","type":"START","displayName":"Gradle tasks: test"}
            {"ts":"2026-06-14T10:00:02Z","type":"TEST_START","displayName":"com.example.FooTest.bar","className":"com.example.FooTest","methodName":"bar"}
            {"ts":"2026-06-14T10:00:03Z","type":"TEST_SUCCESS","displayName":"com.example.FooTest.bar","className":"com.example.FooTest","methodName":"bar"}
            """.trimIndent() + "\n",
        )

        val status = store.loadAssembledStatus(
            projectDir,
            buildId,
            OutputLimitOptions(),
            ProgressResponseOptions(includeProgress = true, includeTestDetails = true),
        ).shouldNotBeNull()

        status["progressAvailable"] shouldBe true
        val progress = status["progress"] as Map<*, *>
        progress["completedTaskCount"] shouldBe 1
        progress["runningTaskCount"] shouldBe 0
        val testDetails = (((progress["recentEvents"] as List<*>).last() as Map<*, *>)["test"] as Map<*, *>)
        testDetails["className"] shouldBe "com.example.FooTest"
        testDetails["methodName"] shouldBe "bar"
        testDetails.containsKey("sourcePath") shouldBe false
    }

    @Test
    fun `loadStatus omits stale mcp error when gradle terminal status wins`(@TempDir projectDir: File) {
        val buildId = "gradle-succeeded-stale-mcp"
        val recordDir = store.recordDirectory(projectDir, buildId).shouldNotBeNull()
        recordDir.mkdirs()
        File(recordDir, McpBuildRecordPaths.GRADLE_RESULT_FILE).writeText(
            encodeMcpJson(
                GradleBuildResult(
                    buildId = buildId,
                    status = "succeeded",
                    startedAt = "2026-06-14T10:00:00Z",
                    finishedAt = "2026-06-14T10:02:00Z",
                    taskNames = listOf("build"),
                ),
            ),
            StandardCharsets.UTF_8,
        )
        File(recordDir, McpBuildRecordPaths.MCP_RESULT_FILE).writeText(
            encodeMcpJson(
                McpBuildResult(
                    buildId = buildId,
                    kind = "tasks",
                    tasks = listOf("build"),
                    testClasses = emptyList(),
                    projectDirectory = projectDir.absolutePath,
                    startedAt = "2026-06-14T10:00:00Z",
                    finishedAt = "2026-06-14T10:01:00Z",
                    status = "failed",
                    outcome = "FAILED",
                    error = "Gradle connection closed",
                    failedTaskCount = 1,
                    failedTasks = listOf(":app:broken"),
                    buildSummary = mapOf("resultLine" to "BUILD FAILED"),
                ),
            ),
            StandardCharsets.UTF_8,
        )
        File(recordDir, McpBuildRecordPaths.STDOUT_LOG).writeText(
            "BUILD SUCCESSFUL in 1s\n",
            StandardCharsets.UTF_8,
        )

        val status = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()

        status["status"] shouldBe "succeeded"
        status.containsKey("error") shouldBe false
        status.containsKey("failedTaskCount") shouldBe false
        (status["buildSummary"] as Map<*, *>)["resultLine"] shouldBe "BUILD SUCCESSFUL in 1s"
    }

    @Test
    fun `loadStatus keeps gradle startedAt and tasks on terminal gradle result only`(@TempDir projectDir: File) {
        val buildId = "gradle-terminal-metadata"
        val recordDir = store.recordDirectory(projectDir, buildId).shouldNotBeNull()
        recordDir.mkdirs()
        File(recordDir, McpBuildRecordPaths.GRADLE_RESULT_FILE).writeText(
            encodeMcpJson(
                GradleBuildResult(
                    buildId = buildId,
                    status = "succeeded",
                    startedAt = "2026-06-14T10:00:00Z",
                    finishedAt = "2026-06-14T10:02:00Z",
                    taskNames = listOf("build", "check"),
                ),
            ),
            StandardCharsets.UTF_8,
        )

        val status = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()

        status["startedAt"] shouldBe "2026-06-14T10:00:00Z"
        status["tasks"] shouldBe listOf("build", "check")
    }

    @Test
    fun `loadStatus prefers gradle running over stale mcp failed after disconnect`(@TempDir projectDir: File) {
        val buildId = "gradle-running-stale-mcp-failed"
        val recordDir = store.recordDirectory(projectDir, buildId).shouldNotBeNull()
        recordDir.mkdirs()
        File(recordDir, McpBuildRecordPaths.GRADLE_RESULT_FILE).writeText(
            encodeMcpJson(
                GradleBuildResult(
                    buildId = buildId,
                    status = "running",
                    startedAt = "2026-06-14T10:00:00Z",
                    taskNames = listOf("build"),
                ),
            ),
            StandardCharsets.UTF_8,
        )
        File(recordDir, McpBuildRecordPaths.MCP_RESULT_FILE).writeText(
            encodeMcpJson(
                McpBuildResult(
                    buildId = buildId,
                    kind = "tasks",
                    tasks = listOf("build"),
                    testClasses = emptyList(),
                    projectDirectory = projectDir.absolutePath,
                    startedAt = "2026-06-14T10:00:00Z",
                    finishedAt = Instant.now().minusSeconds(5).toString(),
                    status = "failed",
                    outcome = "FAILED",
                    error = "Gradle connection closed",
                ),
            ),
            StandardCharsets.UTF_8,
        )

        val status = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()

        status["status"] shouldBe "running"
        status["statusSource"] shouldBe "disk"
        status["liveProgress"] shouldBe false
        status.containsKey("finishedAt") shouldBe false
        status.containsKey("error") shouldBe false
        status.containsKey("outcome") shouldBe false
    }

    @Test
    fun `loadStatus prefers mcp failed when gradle running is stale`(@TempDir projectDir: File) {
        val buildId = "stale-gradle-running"
        val recordDir = store.recordDirectory(projectDir, buildId).shouldNotBeNull()
        recordDir.mkdirs()
        val staleFinishedInstant = Instant.now().minusSeconds(120)
        val staleFinishedAt = staleFinishedInstant.toString()
        val preFinalizeEventTs = staleFinishedInstant.minusSeconds(30).toString()
        File(recordDir, McpBuildRecordPaths.GRADLE_RESULT_FILE).writeText(
            encodeMcpJson(
                GradleBuildResult(
                    buildId = buildId,
                    status = "running",
                    startedAt = "2026-06-14T10:00:00Z",
                    taskNames = listOf("build"),
                ),
            ),
            StandardCharsets.UTF_8,
        )
        File(recordDir, McpBuildRecordPaths.MCP_RESULT_FILE).writeText(
            encodeMcpJson(
                McpBuildResult(
                    buildId = buildId,
                    kind = "tasks",
                    tasks = listOf("build"),
                    testClasses = emptyList(),
                    projectDirectory = projectDir.absolutePath,
                    startedAt = "2026-06-14T10:00:00Z",
                    finishedAt = staleFinishedAt,
                    status = "failed",
                    outcome = "FAILED",
                    error = "Gradle connection closed",
                ),
            ),
            StandardCharsets.UTF_8,
        )
        File(recordDir, McpBuildRecordPaths.EVENTS_FILE).writeText(
            """{"ts":"$preFinalizeEventTs","type":"TASK_START","displayName":":app:build"}""" + "\n",
            StandardCharsets.UTF_8,
        )
        // A fresh events.ndjson mtime counts as post-finalize activity; the dead
        // daemon's log must look untouched since before MCP finalized.
        Files.setLastModifiedTime(
            File(recordDir, McpBuildRecordPaths.EVENTS_FILE).toPath(),
            FileTime.from(staleFinishedInstant.minusSeconds(30)),
        )

        val status = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()

        status["status"] shouldBe "failed"
        status["outcome"] shouldBe "FAILED"
        status["error"] shouldBe "Gradle connection closed"
    }

    @Test
    fun `loadStatus prefers mcp failed when gradle running and events file is missing`(@TempDir projectDir: File) {
        val buildId = "stale-gradle-running-no-events"
        val recordDir = store.recordDirectory(projectDir, buildId).shouldNotBeNull()
        recordDir.mkdirs()
        File(recordDir, McpBuildRecordPaths.GRADLE_RESULT_FILE).writeText(
            encodeMcpJson(
                GradleBuildResult(
                    buildId = buildId,
                    status = "running",
                    startedAt = "2026-06-14T10:00:00Z",
                    taskNames = listOf("build"),
                ),
            ),
            StandardCharsets.UTF_8,
        )
        File(recordDir, McpBuildRecordPaths.MCP_RESULT_FILE).writeText(
            encodeMcpJson(
                McpBuildResult(
                    buildId = buildId,
                    kind = "tasks",
                    tasks = listOf("build"),
                    testClasses = emptyList(),
                    projectDirectory = projectDir.absolutePath,
                    startedAt = "2026-06-14T10:00:00Z",
                    finishedAt = Instant.now().minusSeconds(120).toString(),
                    status = "failed",
                    outcome = "FAILED",
                    error = "Gradle connection closed",
                ),
            ),
            StandardCharsets.UTF_8,
        )

        val status = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()

        status["status"] shouldBe "failed"
        status["outcome"] shouldBe "FAILED"
        status["error"] shouldBe "Gradle connection closed"
    }

    @Test
    fun `loadStatus keeps gradle running when empty events file was written after finalize`(@TempDir projectDir: File) {
        val buildId = "live-gradle-empty-events"
        val recordDir = store.recordDirectory(projectDir, buildId).shouldNotBeNull()
        recordDir.mkdirs()
        File(recordDir, McpBuildRecordPaths.GRADLE_RESULT_FILE).writeText(
            encodeMcpJson(
                GradleBuildResult(
                    buildId = buildId,
                    status = "running",
                    startedAt = "2026-06-14T10:00:00Z",
                    taskNames = listOf("build"),
                ),
            ),
            StandardCharsets.UTF_8,
        )
        File(recordDir, McpBuildRecordPaths.MCP_RESULT_FILE).writeText(
            encodeMcpJson(
                McpBuildResult(
                    buildId = buildId,
                    kind = "tasks",
                    tasks = listOf("build"),
                    testClasses = emptyList(),
                    projectDirectory = projectDir.absolutePath,
                    startedAt = "2026-06-14T10:00:00Z",
                    finishedAt = Instant.now().minusSeconds(120).toString(),
                    status = "failed",
                    outcome = "FAILED",
                    error = "Gradle connection closed",
                ),
            ),
            StandardCharsets.UTF_8,
        )
        // An events.ndjson touched after MCP finalized is a liveness signal even
        // with no parseable events: a live Gradle keeps appending to it.
        File(recordDir, McpBuildRecordPaths.EVENTS_FILE).writeText("", StandardCharsets.UTF_8)

        val status = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()

        status["status"] shouldBe "running"
    }

    @Test
    fun `loadListSummary reclaims stale gradle running when events file is missing`(@TempDir projectDir: File) {
        val buildId = "listed-stale-running"
        store.writeGradleResultToDisk(
            projectDir,
            buildId,
            gradleBuildResult(
                buildId = buildId,
                status = "running",
                taskNames = listOf("build"),
            ),
        )
        store.writeMcpResultToDisk(
            projectDir,
            mcpBuildResult(
                buildId = buildId,
                projectDirectory = projectDir.absolutePath,
                finishedAt = Instant.now().minusSeconds(120).toString(),
                status = "failed",
                outcome = "FAILED",
                error = "Gradle connection closed",
            ),
        )

        val summary = store.loadListSummary(projectDir, buildId).shouldNotBeNull()

        summary.status shouldBe "failed"
        summary.outcome shouldBe "FAILED"
    }

    @Test
    fun `loadStatus keeps gradle running after disconnect when only pre-finalize events exist`(@TempDir projectDir: File) {
        val buildId = "disconnect-with-events"
        val recordDir = store.recordDirectory(projectDir, buildId).shouldNotBeNull()
        recordDir.mkdirs()
        val recentFinishedAt = Instant.now().minusSeconds(5).toString()
        File(recordDir, McpBuildRecordPaths.GRADLE_RESULT_FILE).writeText(
            encodeMcpJson(
                GradleBuildResult(
                    buildId = buildId,
                    status = "running",
                    startedAt = "2026-06-14T10:00:00Z",
                    taskNames = listOf("build"),
                ),
            ),
            StandardCharsets.UTF_8,
        )
        File(recordDir, McpBuildRecordPaths.MCP_RESULT_FILE).writeText(
            encodeMcpJson(
                McpBuildResult(
                    buildId = buildId,
                    kind = "tasks",
                    tasks = listOf("build"),
                    testClasses = emptyList(),
                    projectDirectory = projectDir.absolutePath,
                    startedAt = "2026-06-14T10:00:00Z",
                    finishedAt = recentFinishedAt,
                    status = "failed",
                    outcome = "FAILED",
                    error = "Gradle connection closed",
                ),
            ),
            StandardCharsets.UTF_8,
        )
        File(recordDir, McpBuildRecordPaths.EVENTS_FILE).writeText(
            """
            {"ts":"2026-06-14T10:00:01Z","type":"START","displayName":"Gradle tasks: build"}
            {"ts":"2026-06-14T10:00:02Z","type":"TASK_START","displayName":":app:compileJava"}
            """.trimIndent() + "\n",
            StandardCharsets.UTF_8,
        )

        val status = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()

        status["status"] shouldBe "running"
        status["statusSource"] shouldBe "disk"
        status.containsKey("error") shouldBe false
    }

    @Test
    fun `loadStatus includes failed tasks from events on gradle terminal failed`(@TempDir projectDir: File) {
        val buildId = "gradle-failed-with-events"
        val recordDir = store.recordDirectory(projectDir, buildId).shouldNotBeNull()
        recordDir.mkdirs()
        File(recordDir, McpBuildRecordPaths.GRADLE_RESULT_FILE).writeText(
            encodeMcpJson(
                GradleBuildResult(
                    buildId = buildId,
                    status = "failed",
                    startedAt = "2026-06-14T10:00:00Z",
                    finishedAt = "2026-06-14T10:02:00Z",
                    failure = "Execution failed for task ':app:broken'.",
                    taskNames = listOf("build"),
                ),
            ),
            StandardCharsets.UTF_8,
        )
        File(recordDir, McpBuildRecordPaths.EVENTS_FILE).writeText(
            """
            {"ts":"2026-06-14T10:01:00Z","type":"TASK_START","displayName":":app:broken"}
            {"ts":"2026-06-14T10:01:30Z","type":"TASK_FAIL","displayName":":app:broken","outcome":"broken"}
            {"ts":"2026-06-14T10:02:00Z","type":"BUILD_FINISHED","status":"failed"}
            """.trimIndent() + "\n",
            StandardCharsets.UTF_8,
        )

        val status = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()

        status["status"] shouldBe "failed"
        status["failedTaskCount"] shouldBe 1
        status["failedTasks"] shouldBe listOf(":app:broken")
    }

    @Test
    fun `loadStatus includes failedTests summary from events on gradle terminal failed`(@TempDir projectDir: File) {
        val buildId = "gradle-failed-with-test-details"
        store.writeGradleResultToDisk(
            projectDir,
            buildId,
            gradleBuildResult(
                buildId = buildId,
                status = "failed",
                finishedAt = "2026-06-14T10:02:00Z",
                failure = "Test failed",
                taskNames = listOf("test"),
            ),
        )
        store.writeDiskFile(
            projectDir,
            buildId,
            McpBuildRecordPaths.EVENTS_FILE,
            """
            {"ts":"2026-06-14T10:01:00Z","type":"TEST_FAIL","displayName":"com.example.FooTest.bar","outcome":"boom","className":"com.example.FooTest","methodName":"bar","failureMessage":"boom"}
            {"ts":"2026-06-14T10:02:00Z","type":"BUILD_FINISHED","status":"failed"}
            """.trimIndent() + "\n",
        )

        val status = store.loadAssembledStatus(
            projectDir,
            buildId,
            OutputLimitOptions(),
            ProgressResponseOptions(includeTestDetails = true),
        ).shouldNotBeNull()

        status["status"] shouldBe "failed"
        ((((status["failedTests"] as List<*>).single() as Map<*, *>)["className"])) shouldBe "com.example.FooTest"
        ((((status["failedTests"] as List<*>).single() as Map<*, *>)["failureMessage"])) shouldBe "boom"
    }

    @Test
    fun `loadStatus includes failedTests from events on mcp terminal failed`(@TempDir projectDir: File) {
        val buildId = "mcp-failed-with-test-details"
        store.writeMcpResultToDisk(
            projectDir,
            mcpBuildResult(
                buildId = buildId,
                projectDirectory = projectDir.absolutePath,
                kind = "tests",
                tasks = emptyList(),
                testClasses = listOf("com.example.FooTest"),
                finishedAt = "2026-06-14T10:02:00Z",
                status = "failed",
                outcome = "FAILED",
                error = "Gradle connection closed",
                failedTaskCount = 1,
                failedTasks = listOf(":test"),
            ),
        )
        store.writeDiskFile(
            projectDir,
            buildId,
            McpBuildRecordPaths.EVENTS_FILE,
            """
            {"ts":"2026-06-14T10:01:00Z","type":"TEST_FAIL","displayName":"com.example.FooTest.bar","outcome":"boom","className":"com.example.FooTest","methodName":"bar","failureMessage":"boom"}
            """.trimIndent() + "\n",
        )

        val status = store.loadAssembledStatus(
            projectDir,
            buildId,
            OutputLimitOptions(),
            ProgressResponseOptions(includeTestDetails = true),
        ).shouldNotBeNull()

        status["status"] shouldBe "failed"
        status["failedTasks"] shouldBe listOf(":test")
        ((((status["failedTests"] as List<*>).single() as Map<*, *>)["failureMessage"])) shouldBe "boom"
    }

    @Test
    fun `loadStatus merges distinct persisted problems when gradle terminal failed`(@TempDir projectDir: File) {
        val buildId = "gradle-failed-with-multiple-persisted-problems"
        val recordDir = store.recordDirectory(projectDir, buildId).shouldNotBeNull()
        recordDir.mkdirs()
        File(recordDir, McpBuildRecordPaths.GRADLE_RESULT_FILE).writeText(
            encodeMcpJson(
                GradleBuildResult(
                    buildId = buildId,
                    status = "failed",
                    startedAt = "2026-06-14T10:00:00Z",
                    finishedAt = "2026-06-14T10:02:00Z",
                    failure = "Execution failed for task ':app:broken'.",
                    taskNames = listOf("build"),
                ),
            ),
            StandardCharsets.UTF_8,
        )
        File(recordDir, McpBuildRecordPaths.EVENTS_FILE).writeText(
            """
            {"ts":"2026-06-14T10:01:00Z","type":"TASK_START","displayName":":app:broken"}
            {"ts":"2026-06-14T10:01:30Z","type":"TASK_FAIL","displayName":":app:broken","outcome":"broken"}
            {"ts":"2026-06-14T10:02:00Z","type":"BUILD_FINISHED","status":"failed"}
            """.trimIndent() + "\n",
            StandardCharsets.UTF_8,
        )
        File(recordDir, McpBuildRecordPaths.MCP_RESULT_FILE).writeText(
            encodeMcpJson(
                McpBuildResult(
                    buildId = buildId,
                    kind = "tasks",
                    tasks = listOf("build"),
                    testClasses = emptyList(),
                    projectDirectory = projectDir.absolutePath,
                    startedAt = "2026-06-14T10:00:00Z",
                    finishedAt = "2026-06-14T10:02:00Z",
                    status = "failed",
                    outcome = "FAILED",
                    failedTaskCount = 1,
                    failedTasks = listOf(":app:broken"),
                    problems = listOf(
                        BuildProblemSnapshot(
                            label = "Compilation failed",
                            details = "cannot find symbol",
                            severity = "error",
                        ),
                        BuildProblemSnapshot(
                            label = "Missing dependency",
                            details = "Could not resolve com.example:lib:1.0",
                            severity = "error",
                        ),
                    ),
                ),
            ),
            StandardCharsets.UTF_8,
        )

        val status = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()

        status["status"] shouldBe "failed"
        (status["problems"] as List<*>).map { (it as Map<*, *>)["label"] } shouldBe
            listOf("Compilation failed", "Missing dependency")
    }

    @Test
    fun `loadStatus includes persisted problems on gradle terminal failed`(@TempDir projectDir: File) {
        val buildId = "gradle-failed-with-persisted-problems"
        val recordDir = store.recordDirectory(projectDir, buildId).shouldNotBeNull()
        recordDir.mkdirs()
        File(recordDir, McpBuildRecordPaths.GRADLE_RESULT_FILE).writeText(
            encodeMcpJson(
                GradleBuildResult(
                    buildId = buildId,
                    status = "failed",
                    startedAt = "2026-06-14T10:00:00Z",
                    finishedAt = "2026-06-14T10:02:00Z",
                    failure = "Execution failed for task ':app:broken'.",
                    taskNames = listOf("build"),
                ),
            ),
            StandardCharsets.UTF_8,
        )
        File(recordDir, McpBuildRecordPaths.EVENTS_FILE).writeText(
            """
            {"ts":"2026-06-14T10:01:00Z","type":"TASK_START","displayName":":app:broken"}
            {"ts":"2026-06-14T10:01:30Z","type":"TASK_FAIL","displayName":":app:broken","outcome":"broken"}
            {"ts":"2026-06-14T10:02:00Z","type":"BUILD_FINISHED","status":"failed"}
            """.trimIndent() + "\n",
            StandardCharsets.UTF_8,
        )
        File(recordDir, McpBuildRecordPaths.MCP_RESULT_FILE).writeText(
            encodeMcpJson(
                McpBuildResult(
                    buildId = buildId,
                    kind = "tasks",
                    tasks = listOf("build"),
                    testClasses = emptyList(),
                    projectDirectory = projectDir.absolutePath,
                    startedAt = "2026-06-14T10:00:00Z",
                    finishedAt = "2026-06-14T10:02:00Z",
                    status = "failed",
                    outcome = "FAILED",
                    failedTaskCount = 1,
                    failedTasks = listOf(":app:broken"),
                    problems = listOf(
                        BuildProblemSnapshot(
                            label = "Compilation failed",
                            details = "cannot find symbol",
                            severity = "error",
                            contextualLabel = "Task :app:broken",
                        ),
                    ),
                ),
            ),
            StandardCharsets.UTF_8,
        )

        val status = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()

        status["status"] shouldBe "failed"
        (status["problems"] as List<*>).single().let { problem ->
            (problem as Map<*, *>)["label"] shouldBe "Compilation failed"
            problem["details"] shouldBe "cannot find symbol"
            problem["severity"] shouldBe "error"
            problem["contextualLabel"] shouldBe "Task :app:broken"
        }
    }

    @Test
    fun `loadStatus reports a configuration-cache task as running when disk events have start without finish`(
        @TempDir projectDir: File,
    ) {
        val buildId = "cc-running-start-without-finish"
        store.writeGradleResultToDisk(
            projectDir,
            buildId,
            gradleBuildResult(
                buildId = buildId,
                status = "running",
                taskNames = listOf("build"),
            ),
        )
        store.writeDiskFile(
            projectDir,
            buildId,
            McpBuildRecordPaths.EVENTS_FILE,
            """
            {"ts":"2026-06-14T10:00:01Z","type":"TASK_START","displayName":":app:compileJava"}
            {"ts":"2026-06-14T10:00:02Z","type":"TASK_SUCCESS","displayName":":app:compileJava"}
            {"ts":"2026-06-14T10:00:03Z","type":"TASK_START","displayName":":app:compileKotlin"}
            """.trimIndent() + "\n",
        )

        val status = store.loadAssembledStatus(
            projectDir,
            buildId,
            OutputLimitOptions(),
            ProgressResponseOptions(includeProgress = true),
        ).shouldNotBeNull()

        status["status"] shouldBe "running"
        status["statusSource"] shouldBe "disk"
        status["progressAvailable"] shouldBe true
        val progress = status["progress"] as Map<*, *>
        progress["runningTasks"] shouldBe listOf(":app:compileKotlin")
        progress["runningTaskCount"] shouldBe 1
        progress["completedTasks"] shouldBe listOf(":app:compileJava")
        progress["completedTaskCount"] shouldBe 1
    }

    @Test
    fun `loadStatus reports a configuration-cache test as running when disk events have start without finish`(
        @TempDir projectDir: File,
    ) {
        val buildId = "cc-running-test-start-without-finish"
        store.writeGradleResultToDisk(
            projectDir,
            buildId,
            gradleBuildResult(
                buildId = buildId,
                status = "running",
                taskNames = listOf("test"),
            ),
        )
        store.writeDiskFile(
            projectDir,
            buildId,
            McpBuildRecordPaths.EVENTS_FILE,
            """
            {"ts":"2026-06-14T10:00:01Z","type":"TASK_START","displayName":":test"}
            {"ts":"2026-06-14T10:00:02Z","type":"TEST_START","displayName":"com.example.FooTest.bar()","className":"com.example.FooTest","methodName":"bar()","taskPath":":test"}
            """.trimIndent() + "\n",
        )

        val status = store.loadAssembledStatus(
            projectDir,
            buildId,
            OutputLimitOptions(),
            ProgressResponseOptions(includeProgress = true),
        ).shouldNotBeNull()

        status["status"] shouldBe "running"
        val progress = status["progress"] as Map<*, *>
        progress["runningTasks"] shouldBe listOf(":test", ":test > com.example.FooTest.bar()")
        progress["runningTaskCount"] shouldBe 2
    }

    @Test
    fun `loadStatus clears started tasks from terminal disk progress when finish events are missing`(
        @TempDir projectDir: File,
    ) {
        val buildId = "terminal-start-without-finish"
        store.writeGradleResultToDisk(
            projectDir,
            buildId,
            gradleBuildResult(
                buildId = buildId,
                status = BuildProgressTracker.STATUS_CANCELLED,
                finishedAt = "2026-06-14T10:02:00Z",
                failure = "Build cancelled",
                taskNames = listOf("build"),
            ),
        )
        store.writeDiskFile(
            projectDir,
            buildId,
            McpBuildRecordPaths.EVENTS_FILE,
            """
            {"ts":"2026-06-14T10:00:01Z","type":"TASK_START","displayName":":app:compileJava"}
            {"ts":"2026-06-14T10:00:02Z","type":"TASK_SUCCESS","displayName":":app:compileJava"}
            {"ts":"2026-06-14T10:00:03Z","type":"TASK_START","displayName":":app:compileKotlin"}
            {"ts":"2026-06-14T10:00:04Z","type":"TEST_START","displayName":"com.example.FooTest.bar()","className":"com.example.FooTest","methodName":"bar()","taskPath":":test"}
            """.trimIndent() + "\n",
        )

        val status = store.loadAssembledStatus(
            projectDir,
            buildId,
            OutputLimitOptions(),
            ProgressResponseOptions(includeProgress = true),
        ).shouldNotBeNull()

        status["status"] shouldBe "cancelled"
        status["statusSource"] shouldBe "disk"
        status["progressAvailable"] shouldBe true
        val progress = status["progress"] as Map<*, *>
        progress["runningTasks"] shouldBe emptyList<String>()
        progress["runningTaskCount"] shouldBe 0
        progress["completedTasks"] shouldBe listOf(":app:compileJava")
        progress["completedTaskCount"] shouldBe 1
    }

    @Test
    fun `loadStatus keeps the same test outcome distinct across Gradle tasks`(
        @TempDir projectDir: File,
    ) {
        val buildId = "cc-same-test-across-tasks"
        store.writeGradleResultToDisk(
            projectDir,
            buildId,
            gradleBuildResult(
                buildId = buildId,
                status = "failed",
                finishedAt = "2026-06-14T10:02:00Z",
                failure = "There were failing tests",
                taskNames = listOf("test"),
            ),
        )
        store.writeDiskFile(
            projectDir,
            buildId,
            McpBuildRecordPaths.EVENTS_FILE,
            """
            {"ts":"2026-06-14T10:00:01Z","type":"TASK_START","displayName":":app:test"}
            {"ts":"2026-06-14T10:00:02Z","type":"TASK_START","displayName":":lib:test"}
            {"ts":"2026-06-14T10:00:03Z","type":"TEST_START","displayName":"com.example.SharedTest.sameCase()","className":"com.example.SharedTest","methodName":"sameCase()","taskPath":":app:test"}
            {"ts":"2026-06-14T10:00:04Z","type":"TEST_FAIL","displayName":"com.example.SharedTest.sameCase()","className":"com.example.SharedTest","methodName":"sameCase()","taskPath":":app:test","failureMessage":"app-fail","exceptionType":"org.opentest4j.AssertionFailedError","failureType":"assertion"}
            {"ts":"2026-06-14T10:00:05Z","type":"TEST_START","displayName":"com.example.SharedTest.sameCase()","className":"com.example.SharedTest","methodName":"sameCase()","taskPath":":lib:test"}
            {"ts":"2026-06-14T10:00:06Z","type":"TEST_SUCCESS","displayName":"com.example.SharedTest.sameCase()","className":"com.example.SharedTest","methodName":"sameCase()","taskPath":":lib:test"}
            {"ts":"2026-06-14T10:00:07Z","type":"TASK_FAIL","displayName":":app:test","outcome":"There were failing tests"}
            {"ts":"2026-06-14T10:00:08Z","type":"TASK_SUCCESS","displayName":":lib:test"}
            {"ts":"2026-06-14T10:02:00Z","type":"BUILD_FINISHED","status":"failed"}
            """.trimIndent() + "\n",
        )

        val status = store.loadAssembledStatus(
            projectDir,
            buildId,
            OutputLimitOptions(),
            ProgressResponseOptions(includeProgress = true),
        ).shouldNotBeNull()

        val failedTests = status["testFailures"] as List<*>
        failedTests shouldHaveSize 1
        val failed = failedTests.single() as Map<*, *>
        failed["taskPath"] shouldBe ":app:test"
        failed["message"] shouldBe "app-fail"
        (status["flakyTests"] as? List<*>).orEmpty().shouldBeEmpty()
    }

    @Test
    fun `loadStatus merges a Tooling API failure that omitted the Gradle task path`(
        @TempDir projectDir: File,
    ) {
        val buildId = "cc-merge-missing-task-path"
        store.writeGradleResultToDisk(
            projectDir,
            buildId,
            gradleBuildResult(
                buildId = buildId,
                status = "failed",
                finishedAt = "2026-06-14T10:02:00Z",
                failure = "There were failing tests",
                taskNames = listOf("test"),
            ),
        )
        store.writeDiskFile(
            projectDir,
            buildId,
            McpBuildRecordPaths.EVENTS_FILE,
            """
            {"ts":"2026-06-14T10:00:01Z","type":"TASK_START","displayName":":app:test"}
            {"ts":"2026-06-14T10:00:02Z","type":"TEST_FAIL","displayName":"com.example.SharedTest.sameCase()","className":"com.example.SharedTest","methodName":"sameCase()","taskPath":":app:test","failureMessage":"app-fail","exceptionType":"org.opentest4j.AssertionFailedError","failureType":"assertion"}
            {"ts":"2026-06-14T10:00:03Z","type":"TASK_FAIL","displayName":":app:test","outcome":"There were failing tests"}
            {"ts":"2026-06-14T10:02:00Z","type":"BUILD_FINISHED","status":"failed"}
            """.trimIndent() + "\n",
        )
        store.writeMcpResultToDisk(
            projectDir,
            mcpBuildResult(
                buildId = buildId,
                projectDirectory = projectDir.absolutePath,
                status = "failed",
                outcome = "FAILED",
                error = "There were failing tests",
            ).copy(
                testFailures = listOf(
                    FailedTestSnapshot(
                        className = "com.example.SharedTest",
                        methodName = "sameCase()",
                        displayName = "com.example.SharedTest.sameCase()",
                        failureMessage = "app-fail",
                        exceptionType = "org.opentest4j.AssertionFailedError",
                        failureType = "assertion",
                    ),
                ),
                failedTestCount = 1,
                failedTestNames = listOf("com.example.SharedTest.sameCase()"),
            ),
        )

        val status = store.loadAssembledStatus(
            projectDir,
            buildId,
            OutputLimitOptions(),
            ProgressResponseOptions(includeProgress = true),
        ).shouldNotBeNull()

        val failedTests = status["testFailures"] as List<*>
        failedTests shouldHaveSize 1
        val failed = failedTests.single() as Map<*, *>
        failed["taskPath"] shouldBe ":app:test"
        failed["message"] shouldBe "app-fail"
    }

    @Test
    fun `loadStatus restores CC test failures and problems from task events and gradle-failures without mcp-result`(
        @TempDir projectDir: File,
    ) {
        val buildId = "cc-task-events-without-mcp-result"
        store.writeGradleResultToDisk(
            projectDir,
            buildId,
            gradleBuildResult(
                buildId = buildId,
                status = "failed",
                finishedAt = "2026-06-14T10:02:00Z",
                failure = "There were failing tests",
                taskNames = listOf("test"),
            ),
        )
        store.writeDiskFile(
            projectDir,
            buildId,
            McpBuildRecordPaths.EVENTS_FILE,
            """
            {"ts":"2026-06-14T10:01:00Z","type":"TASK_FAIL","displayName":":test","outcome":"There were failing tests"}
            {"ts":"2026-06-14T10:02:00Z","type":"BUILD_FINISHED","status":"failed"}
            """.trimIndent() + "\n",
        )
        store.writeDiskFile(
            projectDir,
            buildId,
            McpBuildRecordPaths.GRADLE_FAILURES_FILE,
            encodeMcpJson(
                GradleBuildFailures(
                    testFailures = listOf(
                        FailedTestSnapshot(
                            className = "com.example.FooTest",
                            methodName = "bar",
                            displayName = "com.example.FooTest.bar",
                            failureMessage = "expected:<1> but was:<0>",
                            exceptionType = "org.opentest4j.AssertionFailedError",
                            failureType = "assertion",
                        ),
                    ),
                    problems = listOf(
                        BuildProblemSnapshot(
                            label = "Compilation failed",
                            details = "cannot find symbol",
                            severity = "error",
                        ),
                    ),
                ),
            ),
        )

        val status = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()

        status["status"] shouldBe "failed"
        status["statusSource"] shouldBe "disk"
        val failure = (status["testFailures"] as List<*>).single() as Map<*, *>
        failure["className"] shouldBe "com.example.FooTest"
        failure["methodName"] shouldBe "bar"
        failure["message"] shouldBe "expected:<1> but was:<0>"
        failure["failureType"] shouldBe "assertion"
        (status["problems"] as List<*>).single().let { problem ->
            (problem as Map<*, *>)["label"] shouldBe "Compilation failed"
            problem["details"] shouldBe "cannot find symbol"
        }
    }

    @Test
    fun `loadStatus restores CC TEST_FAIL and PROBLEM events without mcp-result`(@TempDir projectDir: File) {
        val buildId = "cc-events-without-mcp-result"
        store.writeGradleResultToDisk(
            projectDir,
            buildId,
            gradleBuildResult(
                buildId = buildId,
                status = "failed",
                finishedAt = "2026-06-14T10:02:00Z",
                failure = "There were failing tests",
                taskNames = listOf("test"),
            ),
        )
        store.writeDiskFile(
            projectDir,
            buildId,
            McpBuildRecordPaths.EVENTS_FILE,
            """
            {"ts":"2026-06-14T10:01:00Z","type":"TASK_FAIL","displayName":":test","outcome":"There were failing tests"}
            {"ts":"2026-06-14T10:01:01Z","type":"TEST_FAIL","displayName":"com.example.FooTest.bar","outcome":"boom","className":"com.example.FooTest","methodName":"bar","failureMessage":"boom","exceptionType":"java.lang.AssertionError","failureType":"assertion"}
            {"ts":"2026-06-14T10:01:02Z","type":"PROBLEM","displayName":":compileJava","label":"Compilation failed","details":"cannot find symbol","severity":"error"}
            {"ts":"2026-06-14T10:02:00Z","type":"BUILD_FINISHED","status":"failed"}
            """.trimIndent() + "\n",
        )

        val status = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()

        status["status"] shouldBe "failed"
        val failure = (status["testFailures"] as List<*>).single() as Map<*, *>
        failure["className"] shouldBe "com.example.FooTest"
        failure["message"] shouldBe "boom"
        (status["problems"] as List<*>).single().let { problem ->
            (problem as Map<*, *>)["label"] shouldBe "Compilation failed"
            problem["details"] shouldBe "cannot find symbol"
            problem["severity"] shouldBe "error"
        }
    }

    @Test
    fun `loadStatus merges mcp-result testFailures when configuration-cache events have only tasks`(
        @TempDir projectDir: File,
    ) {
        val buildId = "cc-task-events-with-mcp-result"
        store.writeGradleResultToDisk(
            projectDir,
            buildId,
            gradleBuildResult(
                buildId = buildId,
                status = "failed",
                finishedAt = "2026-06-14T10:02:00Z",
                failure = "There were failing tests",
                taskNames = listOf("test"),
            ),
        )
        store.writeDiskFile(
            projectDir,
            buildId,
            McpBuildRecordPaths.EVENTS_FILE,
            """
            {"ts":"2026-06-14T10:01:00Z","type":"TASK_FAIL","displayName":":test","outcome":"There were failing tests"}
            {"ts":"2026-06-14T10:02:00Z","type":"BUILD_FINISHED","status":"failed"}
            """.trimIndent() + "\n",
        )
        store.writeMcpResultToDisk(
            projectDir,
            mcpBuildResult(
                buildId = buildId,
                projectDirectory = projectDir.absolutePath,
                kind = "tests",
                tasks = listOf("test"),
                testClasses = listOf("com.example.FooTest"),
                status = "failed",
                outcome = "FAILED",
                error = "There were failing tests",
            ).copy(
                testFailures = listOf(
                    FailedTestSnapshot(
                        className = "com.example.FooTest",
                        methodName = "bar",
                        displayName = "com.example.FooTest.bar",
                        failureMessage = "from mcp",
                        exceptionType = "junit.framework.AssertionFailedError",
                        failureType = "assertion",
                    ),
                ),
                failedTestCount = 1,
                failedTestNames = listOf("com.example.FooTest.bar"),
                problems = listOf(
                    BuildProblemSnapshot(
                        label = "Compilation failed",
                        details = "cannot find symbol",
                        severity = "error",
                    ),
                ),
            ),
        )

        val status = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()

        status["status"] shouldBe "failed"
        val failure = (status["testFailures"] as List<*>).single() as Map<*, *>
        failure["className"] shouldBe "com.example.FooTest"
        failure["methodName"] shouldBe "bar"
        failure["message"] shouldBe "from mcp"
        failure["failureType"] shouldBe "assertion"
        (status["problems"] as List<*>).single().let { problem ->
            (problem as Map<*, *>)["label"] shouldBe "Compilation failed"
        }
    }

    @Test
    fun `loadStatus keeps PROBLEM events when mcp-result is the terminal source`(
        @TempDir projectDir: File,
    ) {
        val buildId = "mcp-terminal-with-problem-events"
        val recordDir = store.recordDirectory(projectDir, buildId).shouldNotBeNull()
        recordDir.mkdirs()
        val staleFinishedInstant = Instant.now().minusSeconds(120)
        val preFinalizeEventTs = staleFinishedInstant.minusSeconds(30).toString()
        store.writeGradleResultToDisk(
            projectDir,
            buildId,
            gradleBuildResult(
                buildId = buildId,
                status = "running",
                startedAt = "2026-06-14T10:00:00Z",
                taskNames = listOf("compileJava"),
            ),
        )
        store.writeDiskFile(
            projectDir,
            buildId,
            McpBuildRecordPaths.EVENTS_FILE,
            """
            {"ts":"$preFinalizeEventTs","type":"TASK_FAIL","displayName":":compileJava","outcome":"Compilation failed"}
            {"ts":"$preFinalizeEventTs","type":"PROBLEM","displayName":":compileJava","label":"Cannot find symbol","details":"cannot find symbol","severity":"error"}
            """.trimIndent() + "\n",
        )
        Files.setLastModifiedTime(
            File(recordDir, McpBuildRecordPaths.EVENTS_FILE).toPath(),
            FileTime.from(staleFinishedInstant.minusSeconds(30)),
        )
        store.writeMcpResultToDisk(
            projectDir,
            mcpBuildResult(
                buildId = buildId,
                projectDirectory = projectDir.absolutePath,
                kind = "tasks",
                tasks = listOf("compileJava"),
                finishedAt = staleFinishedInstant.toString(),
                status = "failed",
                outcome = "FAILED",
                error = "Compilation failed",
            ),
        )

        val status = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()

        status["status"] shouldBe "failed"
        (status["problems"] as List<*>).single().let { problem ->
            (problem as Map<*, *>)["label"] shouldBe "Cannot find symbol"
            problem["details"] shouldBe "cannot find symbol"
        }
    }

    @Test
    fun `loadStatus flags a silent running record as possibly orphaned`(
        @TempDir projectDir: File,
    ) {
        val buildId = "orphaned-running"
        store.writeGradleResultToDisk(
            projectDir,
            buildId,
            gradleBuildResult(
                buildId = buildId,
                status = "running",
                startedAt = "2026-06-14T10:00:00Z",
                taskNames = listOf("compileJava"),
            ),
        )
        store.writeDiskFile(
            projectDir,
            buildId,
            McpBuildRecordPaths.EVENTS_FILE,
            """
            {"ts":"2026-06-14T10:01:00Z","type":"TASK_START","displayName":":compileJava"}
            """.trimIndent() + "\n",
        )
        // No live writer: the events file has been silent far beyond the
        // heartbeat interval, so the owning server and daemon are gone.
        File(projectDir, ".gradle/mcp-builds/$buildId/events.ndjson")
            .setLastModified(Instant.now().minusSeconds(180).toEpochMilli())

        val status = store.loadAssembledStatus(projectDir, buildId).shouldNotBeNull()

        status["status"] shouldBe "running"
        status["possiblyOrphaned"] shouldBe true
    }

    @Test
    fun `loadStatus does not flag a live running record as orphaned`(
        @TempDir projectDir: File,
    ) {
        val buildId = "live-running"
        store.writeGradleResultToDisk(
            projectDir,
            buildId,
            gradleBuildResult(
                buildId = buildId,
                status = "running",
                startedAt = "2026-06-14T10:00:00Z",
                taskNames = listOf("compileJava"),
            ),
        )
        store.writeDiskFile(
            projectDir,
            buildId,
            McpBuildRecordPaths.EVENTS_FILE,
            """
            {"ts":"2026-06-14T10:01:00Z","type":"TASK_START","displayName":":compileJava"}
            """.trimIndent() + "\n",
        )

        val status = store.loadAssembledStatus(projectDir, buildId).shouldNotBeNull()

        status["status"] shouldBe "running"
        status.containsKey("possiblyOrphaned") shouldBe false
    }

    @Test
    fun `loadStatus does not freeze problems report recovery while the build is still running`(
        @TempDir projectDir: File,
    ) {
        val buildId = "cc-running-continue-compile"
        store.writeGradleResultToDisk(
            projectDir,
            buildId,
            gradleBuildResult(
                buildId = buildId,
                status = "running",
                startedAt = "2026-06-14T10:00:00Z",
                taskNames = listOf("compileJava", "compileTestJava"),
            ),
        )
        store.writeDiskFile(
            projectDir,
            buildId,
            McpBuildRecordPaths.EVENTS_FILE,
            """
            {"ts":"2026-06-14T10:01:00Z","type":"TASK_FAIL","displayName":":compileJava","outcome":"Compilation failed"}
            """.trimIndent() + "\n",
        )
        val report = File(projectDir, "build/reports/problems/problems-report.html").apply {
            parentFile.mkdirs()
            writeText(
                """
                <html><body>
                <script type="application/json" id="diagnostics">
                [{"problemId":[{"displayName":"Cannot find symbol"}],"severity":"ERROR","problemDetails":"cannot find symbol"}]
                </script>
                </body></html>
                """.trimIndent(),
            )
            setLastModified(Instant.parse("2026-06-14T10:01:01Z").toEpochMilli())
        }

        val running = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()
        running["status"] shouldBe "running"
        File(projectDir, ".gradle/mcp-builds/$buildId/${McpBuildRecordPaths.PROBLEMS_REPORT_RECOVERED_FILE}")
            .isFile shouldBe false

        report.writeText(
            """
            <html><body>
            <script type="application/json" id="diagnostics">
            [{"problemId":[{"displayName":"Cannot find symbol"}],"severity":"ERROR","problemDetails":"cannot find symbol"},{"problemId":[{"displayName":"Incompatible types"}],"severity":"ERROR","problemDetails":"incompatible types"}]
            </script>
            </body></html>
            """.trimIndent(),
        )
        report.setLastModified(Instant.parse("2026-06-14T10:01:30Z").toEpochMilli())

        val laterRunning = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()
        laterRunning["status"] shouldBe "running"
        File(projectDir, ".gradle/mcp-builds/$buildId/${McpBuildRecordPaths.PROBLEMS_REPORT_RECOVERED_FILE}")
            .isFile shouldBe false

        store.writeGradleResultToDisk(
            projectDir,
            buildId,
            gradleBuildResult(
                buildId = buildId,
                status = "failed",
                startedAt = "2026-06-14T10:00:00Z",
                finishedAt = "2026-06-14T10:02:00Z",
                failure = "Execution failed for task ':compileTestJava'.",
                taskNames = listOf("compileJava", "compileTestJava"),
            ),
        )
        report.setLastModified(Instant.parse("2026-06-14T10:02:00.100Z").toEpochMilli())

        val terminal = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()
        terminal["status"] shouldBe "failed"
        (terminal["problems"] as List<*>).map { (it as Map<*, *>)["label"] } shouldBe
            listOf("Cannot find symbol", "Incompatible types")
        File(projectDir, ".gradle/mcp-builds/$buildId/${McpBuildRecordPaths.PROBLEMS_REPORT_RECOVERED_FILE}")
            .isFile shouldBe true
    }

    @Test
    fun `loadStatus restores compile problems from a late problems report without mcp-result`(
        @TempDir projectDir: File,
    ) {
        val buildId = "cc-late-problems-report"
        store.writeGradleResultToDisk(
            projectDir,
            buildId,
            gradleBuildResult(
                buildId = buildId,
                status = "failed",
                startedAt = "2026-06-14T10:00:00Z",
                finishedAt = "2026-06-14T10:02:00Z",
                failure = "Execution failed for task ':compileJava'.",
                taskNames = listOf("compileJava"),
            ),
        )
        store.writeDiskFile(
            projectDir,
            buildId,
            McpBuildRecordPaths.EVENTS_FILE,
            """
            {"ts":"2026-06-14T10:01:00Z","type":"TASK_FAIL","displayName":":compileJava","outcome":"Compilation failed"}
            {"ts":"2026-06-14T10:02:00Z","type":"BUILD_FINISHED","status":"failed"}
            """.trimIndent() + "\n",
        )
        val reportDir = File(projectDir, "build/reports/problems").apply { mkdirs() }
        File(reportDir, "problems-report.html").writeText(
            """
            <html><body>
            <script type="application/json" id="diagnostics">
            [{"problemId":[{"name":"Compilation","displayName":"Compilation"},{"name":"Java","displayName":"Java"},{"name":"Cannot find symbol","displayName":"Cannot find symbol"}],"severity":"ERROR","problemDetails":"cannot find symbol","contextualLabel":"cannot find symbol","solutions":["Fix the missing symbol"],"locations":[{"path":"src/main/java/com/example/Broken.java","line":2,"column":27}]}]
            </script>
            </body></html>
            """.trimIndent(),
        )
        File(reportDir, "problems-report.html").setLastModified(Instant.parse("2026-06-14T10:02:00.100Z").toEpochMilli())

        val status = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()

        status["status"] shouldBe "failed"
        (status["problems"] as List<*>).single().let { problem ->
            (problem as Map<*, *>)["label"] shouldBe "Cannot find symbol"
            problem["details"] shouldBe "cannot find symbol"
            problem["severity"] shouldBe "error"
        }
        File(projectDir, ".gradle/mcp-builds/$buildId/${McpBuildRecordPaths.GRADLE_FAILURES_FILE}").isFile shouldBe true
    }

    @Test
    fun `loadStatus restores Kotlin compiler problems from a late problems report without mcp-result`(
        @TempDir projectDir: File,
    ) {
        val buildId = "cc-late-kotlin-problems-report"
        store.writeGradleResultToDisk(
            projectDir,
            buildId,
            gradleBuildResult(
                buildId = buildId,
                status = "failed",
                startedAt = "2026-06-14T10:00:00Z",
                finishedAt = "2026-06-14T10:02:00Z",
                failure = "Execution failed for task ':compileKotlin'.",
                taskNames = listOf("compileKotlin"),
            ),
        )
        store.writeDiskFile(
            projectDir,
            buildId,
            McpBuildRecordPaths.EVENTS_FILE,
            """
            {"ts":"2026-06-14T10:01:00Z","type":"TASK_FAIL","displayName":":compileKotlin","outcome":"Execution failed for task ':compileKotlin'."}
            {"ts":"2026-06-14T10:02:00Z","type":"BUILD_FINISHED","status":"failed"}
            """.trimIndent() + "\n",
        )
        val reportDir = File(projectDir, "build/reports/problems").apply { mkdirs() }
        File(reportDir, "problems-report.html").writeText(
            """
            <html><body>
            <script type="application/json" id="diagnostics">
            [{"problemId":[{"name":"kotlin","displayName":"Kotlin"},{"name":"compiler:error","displayName":"Kotlin Compiler Error"},{"name":"UNRESOLVED_REFERENCE","displayName":"Kotlin compiler: UNRESOLVED_REFERENCE"}],"severity":"ERROR","problemDetails":"Unresolved reference 'missingSymbol'.","contextualLabel":"Kotlin compiler error","locations":[{"path":"src/main/kotlin/com/example/Broken.kt","line":2,"column":16}]}]
            </script>
            </body></html>
            """.trimIndent(),
        )
        File(reportDir, "problems-report.html").setLastModified(Instant.parse("2026-06-14T10:02:00.100Z").toEpochMilli())

        val status = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()

        status["status"] shouldBe "failed"
        (status["problems"] as List<*>).single().let { problem ->
            (problem as Map<*, *>)["label"] shouldBe "Kotlin compiler: UNRESOLVED_REFERENCE"
            problem["details"] shouldBe "Unresolved reference 'missingSymbol'."
            problem["severity"] shouldBe "error"
            val location = ((problem["originLocations"] as List<*>).single() as Map<*, *>)
            location["path"] shouldBe "src/main/kotlin/com/example/Broken.kt"
            location["line"] shouldBe 2
            location["column"] shouldBe 16
        }
        File(projectDir, ".gradle/mcp-builds/$buildId/${McpBuildRecordPaths.GRADLE_FAILURES_FILE}").isFile shouldBe true
    }

    @Test
    fun `loadStatus ignores a report rewrite whose requested tasks belong to another build`(
        @TempDir projectDir: File,
    ) {
        val buildId = "cc-nonmcp-report-rewrite"
        store.writeGradleResultToDisk(
            projectDir,
            buildId,
            gradleBuildResult(
                buildId = buildId,
                status = "failed",
                startedAt = "2026-06-14T10:00:00Z",
                finishedAt = "2026-06-14T10:02:00Z",
                failure = "Execution failed for task ':compileKotlin'.",
                taskNames = listOf("compileKotlin"),
            ),
        )
        store.writeDiskFile(
            projectDir,
            buildId,
            McpBuildRecordPaths.EVENTS_FILE,
            """
            {"ts":"2026-06-14T10:01:00Z","type":"TASK_FAIL","displayName":":compileKotlin","outcome":"Execution failed for task ':compileKotlin'."}
            {"ts":"2026-06-14T10:02:00Z","type":"BUILD_FINISHED","status":"failed"}
            """.trimIndent() + "\n",
        )
        val reportDir = File(projectDir, "build/reports/problems").apply { mkdirs() }
        // A later non-MCP build running different tasks rewrote the shared report
        // within the finish-time skew; its diagnostics must not be attributed to
        // the older compile failure.
        File(reportDir, "problems-report.html").writeText(
            """
            <html><body>
            <script type="application/json" id="problems-summary">
            {"buildName":"build ':'","requestedTasks":"test","documentationLink":"https://docs.gradle.org/9.9.4/userguide/reporting_problems.html","groups":[]}
            </script>
            <script type="application/json" id="diagnostics">
            [{"problemId":[{"name":"kotlin","displayName":"Kotlin"},{"name":"compiler:error","displayName":"Kotlin Compiler Error"},{"name":"UNRESOLVED_REFERENCE","displayName":"Kotlin compiler: UNRESOLVED_REFERENCE"}],"severity":"ERROR","problemDetails":"Unresolved reference 'missingSymbol'.","contextualLabel":"Kotlin compiler error","locations":[]}]
            </script>
            </body></html>
            """.trimIndent(),
        )
        File(reportDir, "problems-report.html").setLastModified(Instant.parse("2026-06-14T10:02:00.100Z").toEpochMilli())

        val status = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()

        status["status"] shouldBe "failed"
        (status["problems"] as List<*>).none {
            (it as Map<*, *>)["label"] == "Kotlin compiler: UNRESOLVED_REFERENCE"
        } shouldBe true
    }

    @Test
    fun `loadStatus recovers from a report whose invocation line carries task-bound options`(
        @TempDir projectDir: File,
    ) {
        val buildId = "cc-report-with-test-filter"
        store.writeGradleResultToDisk(
            projectDir,
            buildId,
            gradleBuildResult(
                buildId = buildId,
                status = "failed",
                startedAt = "2026-06-14T10:00:00Z",
                finishedAt = "2026-06-14T10:02:00Z",
                failure = "Execution failed for task ':compileTestJava'.",
                taskNames = listOf("test"),
            ),
        )
        store.writeDiskFile(
            projectDir,
            buildId,
            McpBuildRecordPaths.EVENTS_FILE,
            """
            {"ts":"2026-06-14T10:01:00Z","type":"TASK_FAIL","displayName":":compileTestJava","outcome":"Compilation failed"}
            {"ts":"2026-06-14T10:02:00Z","type":"BUILD_FINISHED","status":"failed"}
            """.trimIndent() + "\n",
        )
        val reportDir = File(projectDir, "build/reports/problems").apply { mkdirs() }
        File(reportDir, "problems-report.html").writeText(
            """
            <html><body>
            <script type="application/json" id="problems-summary">
            {"buildName":"build ':'","requestedTasks":"test --tests com.example.FooTest","documentationLink":"https://docs.gradle.org/9.9.4/userguide/reporting_problems.html","groups":[]}
            </script>
            <script type="application/json" id="diagnostics">
            [{"problemId":[{"displayName":"Incompatible types"}],"severity":"ERROR","problemDetails":"incompatible types"}]
            </script>
            </body></html>
            """.trimIndent(),
        )
        File(reportDir, "problems-report.html").setLastModified(Instant.parse("2026-06-14T10:02:00.100Z").toEpochMilli())

        val status = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()

        (status["problems"] as List<*>).any {
            (it as Map<*, *>)["label"] == "Incompatible types"
        } shouldBe true
    }

    @Test
    fun `loadStatus recovers from a report whose requested tasks match the build`(
        @TempDir projectDir: File,
    ) {
        val buildId = "cc-matching-report-tasks"
        store.writeGradleResultToDisk(
            projectDir,
            buildId,
            gradleBuildResult(
                buildId = buildId,
                status = "failed",
                startedAt = "2026-06-14T10:00:00Z",
                finishedAt = "2026-06-14T10:02:00Z",
                failure = "Execution failed for task ':compileKotlin'.",
                taskNames = listOf("compileKotlin"),
            ),
        )
        store.writeDiskFile(
            projectDir,
            buildId,
            McpBuildRecordPaths.EVENTS_FILE,
            """
            {"ts":"2026-06-14T10:01:00Z","type":"TASK_FAIL","displayName":":compileKotlin","outcome":"Execution failed for task ':compileKotlin'."}
            {"ts":"2026-06-14T10:02:00Z","type":"BUILD_FINISHED","status":"failed"}
            """.trimIndent() + "\n",
        )
        val reportDir = File(projectDir, "build/reports/problems").apply { mkdirs() }
        File(reportDir, "problems-report.html").writeText(
            """
            <html><body>
            <script type="application/json" id="problems-summary">
            {"buildName":"build ':'","requestedTasks":"compileKotlin","documentationLink":"https://docs.gradle.org/9.9.4/userguide/reporting_problems.html","groups":[]}
            </script>
            <script type="application/json" id="diagnostics">
            [{"problemId":[{"name":"kotlin","displayName":"Kotlin"},{"name":"compiler:error","displayName":"Kotlin Compiler Error"},{"name":"UNRESOLVED_REFERENCE","displayName":"Kotlin compiler: UNRESOLVED_REFERENCE"}],"severity":"ERROR","problemDetails":"Unresolved reference 'missingSymbol'.","contextualLabel":"Kotlin compiler error","locations":[]}]
            </script>
            </body></html>
            """.trimIndent(),
        )
        File(reportDir, "problems-report.html").setLastModified(Instant.parse("2026-06-14T10:02:00.100Z").toEpochMilli())

        val status = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()

        (status["problems"] as List<*>).any {
            (it as Map<*, *>)["label"] == "Kotlin compiler: UNRESOLVED_REFERENCE"
        } shouldBe true
    }

    @Test
    fun `loadStatus merges Kotlin report locations onto a compiler-message snapshot`(
        @TempDir projectDir: File,
    ) {
        val buildId = "cc-kotlin-compiler-message-then-report"
        store.writeGradleResultToDisk(
            projectDir,
            buildId,
            gradleBuildResult(
                buildId = buildId,
                status = "failed",
                startedAt = "2026-06-14T10:00:00Z",
                finishedAt = "2026-06-14T10:02:00Z",
                failure = "Execution failed for task ':compileKotlin'.",
                taskNames = listOf("compileKotlin"),
            ),
        )
        store.writeDiskFile(
            projectDir,
            buildId,
            McpBuildRecordPaths.EVENTS_FILE,
            """
            {"ts":"2026-06-14T10:01:00Z","type":"TASK_FAIL","displayName":":compileKotlin","outcome":"Execution failed for task ':compileKotlin'."}
            {"ts":"2026-06-14T10:02:00Z","type":"BUILD_FINISHED","status":"failed"}
            """.trimIndent() + "\n",
        )
        store.writeDiskFile(
            projectDir,
            buildId,
            McpBuildRecordPaths.GRADLE_FAILURES_FILE,
            encodeMcpJson(
                GradleBuildFailures(
                    problems = listOf(
                        BuildProblemSnapshot(
                            label = "Compilation error",
                            details = "Unresolved reference 'missingSymbol'.",
                            severity = "error",
                            contextualLabel = "Unresolved reference 'missingSymbol'.",
                        ),
                    ),
                ),
            ),
        )
        val reportDir = File(projectDir, "build/reports/problems").apply { mkdirs() }
        File(reportDir, "problems-report.html").writeText(
            """
            <html><body>
            <script type="application/json" id="diagnostics">
            [{"problemId":[{"name":"kotlin","displayName":"Kotlin"},{"name":"compiler:error","displayName":"Kotlin Compiler Error"},{"name":"UNRESOLVED_REFERENCE","displayName":"Kotlin compiler: UNRESOLVED_REFERENCE"}],"severity":"ERROR","problemDetails":"Unresolved reference 'missingSymbol'.","contextualLabel":"Kotlin compiler error","locations":[{"path":"src/main/kotlin/com/example/Broken.kt","line":2,"column":16}]}]
            </script>
            </body></html>
            """.trimIndent(),
        )
        File(reportDir, "problems-report.html").setLastModified(Instant.parse("2026-06-14T10:02:00.100Z").toEpochMilli())

        val status = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()

        val located = (status["problems"] as List<*>).map { it as Map<*, *> }
            .first { it["label"] == "Kotlin compiler: UNRESOLVED_REFERENCE" }
        located["details"] shouldBe "Unresolved reference 'missingSymbol'."
        val location = ((located["originLocations"] as List<*>).single() as Map<*, *>)
        location["path"] shouldBe "src/main/kotlin/com/example/Broken.kt"
        location["line"] shouldBe 2
        location["column"] shouldBe 16
    }

    @Test
    fun `loadStatus does not restore a later report rewrite onto a stale gradle running record`(
        @TempDir projectDir: File,
    ) {
        val buildId = "cc-stale-running-later-rewrite"
        val staleFinishedInstant = Instant.parse("2026-06-14T10:02:00Z")
        store.writeGradleResultToDisk(
            projectDir,
            buildId,
            gradleBuildResult(
                buildId = buildId,
                status = "running",
                startedAt = "2026-06-14T10:00:00Z",
                taskNames = listOf("compileJava"),
            ),
        )
        store.writeDiskFile(
            projectDir,
            buildId,
            McpBuildRecordPaths.EVENTS_FILE,
            """
            {"ts":"2026-06-14T10:01:00Z","type":"TASK_FAIL","displayName":":compileJava","outcome":"Compilation failed"}
            """.trimIndent() + "\n",
        )
        Files.setLastModifiedTime(
            File(projectDir, ".gradle/mcp-builds/$buildId/${McpBuildRecordPaths.EVENTS_FILE}").toPath(),
            FileTime.from(staleFinishedInstant.minusSeconds(30)),
        )
        store.writeMcpResultToDisk(
            projectDir,
            mcpBuildResult(
                buildId = buildId,
                projectDirectory = projectDir.absolutePath,
                kind = "tasks",
                tasks = listOf("compileJava"),
                finishedAt = staleFinishedInstant.toString(),
                status = "failed",
                outcome = "FAILED",
                error = "Gradle connection closed",
            ),
        )
        val reportDir = File(projectDir, "build/reports/problems").apply { mkdirs() }
        File(reportDir, "problems-report.html").writeText(
            """
            <html><body>
            <script type="application/json" id="diagnostics">
            [{"problemId":[{"displayName":"Incompatible types"}],"severity":"ERROR","problemDetails":"incompatible types"}]
            </script>
            </body></html>
            """.trimIndent(),
        )
        File(reportDir, "problems-report.html").setLastModified(Instant.parse("2026-06-14T10:02:01Z").toEpochMilli())

        val status = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()

        status["status"] shouldBe "failed"
        (status["problems"] as List<*>).none { problem ->
            (problem as Map<*, *>)["label"] == "Incompatible types"
        } shouldBe true
    }

    @Test
    fun `report recovery ignores a rewrite long after a stale running record went silent`(
        @TempDir projectDir: File,
    ) {
        val artifacts = staleRunningArtifacts(projectDir)
        writeProblemsReport(projectDir, "2026-06-14T10:05:00Z")

        GradleProblemsReportReader.problemsForFailedCompile(artifacts, "running", true) shouldBe emptyList()
    }

    @Test
    fun `report recovery accepts a rewrite near a running build last sign of life`(
        @TempDir projectDir: File,
    ) {
        val artifacts = staleRunningArtifacts(projectDir)
        writeProblemsReport(projectDir, "2026-06-14T10:01:00.300Z")

        GradleProblemsReportReader.problemsForFailedCompile(artifacts, "running", true)
            .map { it.label } shouldBe listOf("Incompatible types")
    }

    @Test
    fun `loadStatus does not restore a non-MCP report rewrite inside the previous two-second window`(
        @TempDir projectDir: File,
    ) {
        val olderId = "cc-older-one-second-rewrite"
        store.writeGradleResultToDisk(
            projectDir,
            olderId,
            gradleBuildResult(
                buildId = olderId,
                status = "failed",
                startedAt = "2026-06-14T10:00:00Z",
                finishedAt = "2026-06-14T10:02:00Z",
                failure = "Execution failed for task ':compileJava'.",
                taskNames = listOf("compileJava"),
            ),
        )
        store.writeDiskFile(
            projectDir,
            olderId,
            McpBuildRecordPaths.EVENTS_FILE,
            """
            {"ts":"2026-06-14T10:01:00Z","type":"TASK_FAIL","displayName":":compileJava","outcome":"Compilation failed"}
            {"ts":"2026-06-14T10:02:00Z","type":"BUILD_FINISHED","status":"failed"}
            """.trimIndent() + "\n",
        )
        val reportDir = File(projectDir, "build/reports/problems").apply { mkdirs() }
        File(reportDir, "problems-report.html").writeText(
            """
            <html><body>
            <script type="application/json" id="diagnostics">
            [{"problemId":[{"displayName":"Incompatible types"}],"severity":"ERROR","problemDetails":"incompatible types"}]
            </script>
            </body></html>
            """.trimIndent(),
        )
        File(reportDir, "problems-report.html").setLastModified(Instant.parse("2026-06-14T10:02:01Z").toEpochMilli())

        val status = store.loadAssembledStatus(projectDir, olderId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()

        (status["problems"] as List<*>).none { problem ->
            (problem as Map<*, *>)["label"] == "Incompatible types"
        } shouldBe true
        (status["problems"] as List<*>).single().let { problem ->
            (problem as Map<*, *>)["label"] shouldBe "Compilation failed"
        }
    }

    @Test
    fun `loadStatus does not restore a later non-MCP report rewrite onto an unread older compile failure`(
        @TempDir projectDir: File,
    ) {
        val olderId = "cc-older-nonmcp-rewrite"
        store.writeGradleResultToDisk(
            projectDir,
            olderId,
            gradleBuildResult(
                buildId = olderId,
                status = "failed",
                startedAt = "2026-06-14T10:00:00Z",
                finishedAt = "2026-06-14T10:02:00Z",
                failure = "Execution failed for task ':compileJava'.",
                taskNames = listOf("compileJava"),
            ),
        )
        store.writeDiskFile(
            projectDir,
            olderId,
            McpBuildRecordPaths.EVENTS_FILE,
            """
            {"ts":"2026-06-14T10:01:00Z","type":"TASK_FAIL","displayName":":compileJava","outcome":"Compilation failed"}
            {"ts":"2026-06-14T10:02:00Z","type":"BUILD_FINISHED","status":"failed"}
            """.trimIndent() + "\n",
        )
        val reportDir = File(projectDir, "build/reports/problems").apply { mkdirs() }
        File(reportDir, "problems-report.html").writeText(
            """
            <html><body>
            <script type="application/json" id="diagnostics">
            [{"problemId":[{"displayName":"Incompatible types"}],"severity":"ERROR","problemDetails":"incompatible types"}]
            </script>
            </body></html>
            """.trimIndent(),
        )
        File(reportDir, "problems-report.html").setLastModified(Instant.parse("2026-06-14T10:02:03Z").toEpochMilli())

        val status = store.loadAssembledStatus(projectDir, olderId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()

        (status["problems"] as List<*>).none { problem ->
            (problem as Map<*, *>)["label"] == "Incompatible types"
        } shouldBe true
        (status["problems"] as List<*>).single().let { problem ->
            (problem as Map<*, *>)["label"] shouldBe "Compilation failed"
        }
    }

    @Test
    fun `loadStatus does not freeze a later build report onto an unread older compile failure`(
        @TempDir projectDir: File,
    ) {
        val olderId = "cc-older-java-compile"
        val laterId = "cc-later-java-compile"
        store.writeGradleResultToDisk(
            projectDir,
            olderId,
            gradleBuildResult(
                buildId = olderId,
                status = "failed",
                startedAt = "2026-06-14T10:00:00Z",
                finishedAt = "2026-06-14T10:02:00Z",
                failure = "Execution failed for task ':compileJava'.",
                taskNames = listOf("compileJava"),
            ),
        )
        store.writeDiskFile(
            projectDir,
            olderId,
            McpBuildRecordPaths.EVENTS_FILE,
            """
            {"ts":"2026-06-14T10:01:00Z","type":"TASK_FAIL","displayName":":compileJava","outcome":"Compilation failed"}
            {"ts":"2026-06-14T10:02:00Z","type":"BUILD_FINISHED","status":"failed"}
            """.trimIndent() + "\n",
        )
        store.writeGradleResultToDisk(
            projectDir,
            laterId,
            gradleBuildResult(
                buildId = laterId,
                status = "failed",
                startedAt = "2026-06-14T10:02:01Z",
                finishedAt = "2026-06-14T10:02:02Z",
                failure = "Execution failed for task ':compileJava'.",
                taskNames = listOf("compileJava"),
            ),
        )
        val reportDir = File(projectDir, "build/reports/problems").apply { mkdirs() }
        File(reportDir, "problems-report.html").writeText(
            """
            <html><body>
            <script type="application/json" id="diagnostics">
            [{"problemId":[{"displayName":"Incompatible types"}],"severity":"ERROR","problemDetails":"incompatible types"}]
            </script>
            </body></html>
            """.trimIndent(),
        )
        File(reportDir, "problems-report.html").setLastModified(Instant.parse("2026-06-14T10:02:03Z").toEpochMilli())

        val status = store.loadAssembledStatus(projectDir, olderId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()

        (status["problems"] as List<*>).none { problem ->
            (problem as Map<*, *>)["label"] == "Incompatible types"
        } shouldBe true
        (status["problems"] as List<*>).single().let { problem ->
            (problem as Map<*, *>)["label"] shouldBe "Compilation failed"
        }
    }

    @Test
    fun `loadStatus keeps recovered compile problems after a later report rewrite`(
        @TempDir projectDir: File,
    ) {
        val buildId = "cc-persist-recovered-problems"
        store.writeGradleResultToDisk(
            projectDir,
            buildId,
            gradleBuildResult(
                buildId = buildId,
                status = "failed",
                startedAt = "2026-06-14T10:00:00Z",
                finishedAt = "2026-06-14T10:02:00Z",
                failure = "Execution failed for task ':compileJava'.",
                taskNames = listOf("compileJava"),
            ),
        )
        store.writeDiskFile(
            projectDir,
            buildId,
            McpBuildRecordPaths.EVENTS_FILE,
            """
            {"ts":"2026-06-14T10:01:00Z","type":"TASK_FAIL","displayName":":compileJava","outcome":"Compilation failed"}
            {"ts":"2026-06-14T10:02:00Z","type":"BUILD_FINISHED","status":"failed"}
            """.trimIndent() + "\n",
        )
        val report = File(projectDir, "build/reports/problems/problems-report.html").apply {
            parentFile.mkdirs()
            writeText(
                """
                <html><body>
                <script type="application/json" id="diagnostics">
                [{"problemId":[{"displayName":"Cannot find symbol"}],"severity":"ERROR","problemDetails":"cannot find symbol"}]
                </script>
                </body></html>
                """.trimIndent(),
            )
            setLastModified(Instant.parse("2026-06-14T10:02:00.100Z").toEpochMilli())
        }

        val first = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()
        (first["problems"] as List<*>).single().let { problem ->
            (problem as Map<*, *>)["label"] shouldBe "Cannot find symbol"
        }

        report.writeText(
            """
            <html><body>
            <script type="application/json" id="diagnostics">
            [{"problemId":[{"displayName":"Incompatible types"}],"severity":"ERROR","problemDetails":"incompatible types"}]
            </script>
            </body></html>
            """.trimIndent(),
        )
        report.setLastModified(Instant.parse("2026-06-14T10:02:03Z").toEpochMilli())

        val second = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()
        (second["problems"] as List<*>).single().let { problem ->
            (problem as Map<*, *>)["label"] shouldBe "Cannot find symbol"
            problem["details"] shouldBe "cannot find symbol"
        }
    }

    @Test
    fun `loadStatus ignores problems-report warnings and keeps the compile failure`(
        @TempDir projectDir: File,
    ) {
        val buildId = "cc-warning-only-problems-report"
        store.writeGradleResultToDisk(
            projectDir,
            buildId,
            gradleBuildResult(
                buildId = buildId,
                status = "failed",
                startedAt = "2026-06-14T10:00:00Z",
                finishedAt = "2026-06-14T10:02:00Z",
                failure = "Execution failed for task ':compileKotlin'.",
                taskNames = listOf("compileKotlin"),
            ),
        )
        store.writeDiskFile(
            projectDir,
            buildId,
            McpBuildRecordPaths.EVENTS_FILE,
            """
            {"ts":"2026-06-14T10:01:00Z","type":"TASK_FAIL","displayName":":compileKotlin","outcome":"Compilation error. See log for more details"}
            {"ts":"2026-06-14T10:02:00Z","type":"BUILD_FINISHED","status":"failed"}
            """.trimIndent() + "\n",
        )
        val reportDir = File(projectDir, "build/reports/problems").apply { mkdirs() }
        File(reportDir, "problems-report.html").writeText(
            """
            <html><body>
            <script type="application/json" id="diagnostics">
            [{"problemId":[{"name":"deprecation","displayName":"Method usage"}],"severity":"WARNING","problemDetails":"This is scheduled to be removed in Gradle 11."}]
            </script>
            </body></html>
            """.trimIndent(),
        )
        File(reportDir, "problems-report.html").setLastModified(Instant.parse("2026-06-14T10:02:00.100Z").toEpochMilli())

        val status = store.loadAssembledStatus(projectDir, buildId, OutputLimitOptions(), ProgressResponseOptions())
            .shouldNotBeNull()

        status["status"] shouldBe "failed"
        (status["problems"] as List<*>).single().let { problem ->
            (problem as Map<*, *>)["label"] shouldBe "Compilation failed"
            problem["details"] shouldBe "Compilation error. See log for more details"
            problem["severity"] shouldBe "error"
        }
    }

    @Test
    fun `loadArtifacts restores stdout total chars from mcp result`(@TempDir projectDir: File) {
        val buildId = "truncated-stdout"
        val recordDir = store.recordDirectory(projectDir, buildId).shouldNotBeNull()
        recordDir.mkdirs()
        val tail = "BUILD SUCCESSFUL in 1s\n"
        File(recordDir, McpBuildRecordPaths.STDOUT_LOG).writeText(tail, StandardCharsets.UTF_8)
        File(recordDir, McpBuildRecordPaths.MCP_RESULT_FILE).writeText(
            encodeMcpJson(
                McpBuildResult(
                    buildId = buildId,
                    kind = "tasks",
                    tasks = listOf("build"),
                    testClasses = emptyList(),
                    projectDirectory = projectDir.absolutePath,
                    startedAt = "2026-06-14T10:00:00Z",
                    finishedAt = "2026-06-14T10:01:00Z",
                    status = "succeeded",
                    outcome = "SUCCESS",
                    stdoutTotalChars = 10_000,
                ),
            ),
            StandardCharsets.UTF_8,
        )

        val artifacts = store.loadArtifacts(projectDir, buildId).shouldNotBeNull()

        artifacts.stdout.text shouldBe tail
        artifacts.stdout.totalChars shouldBe 10_000
    }

    @Test
    fun `loadStatus rejects unsafe buildId`(@TempDir projectDir: File) {
        val leakedDir = File(projectDir, ".gradle/leaked-build")
        leakedDir.mkdirs()
        File(leakedDir, McpBuildRecordPaths.MCP_RESULT_FILE).writeText(
            encodeMcpJson(
                McpBuildResult(
                    buildId = "leaked",
                    kind = "tasks",
                    tasks = listOf("build"),
                    testClasses = emptyList(),
                    projectDirectory = projectDir.absolutePath,
                    startedAt = "2026-06-14T10:00:00Z",
                    finishedAt = "2026-06-14T10:01:00Z",
                    status = "succeeded",
                    outcome = "SUCCESS",
                ),
            ),
            StandardCharsets.UTF_8,
        )

        store.loadAssembledStatus(projectDir, "../leaked-build", OutputLimitOptions(), ProgressResponseOptions()).shouldBeNull()
        store.loadAssembledStatus(projectDir, "..\\leaked-build", OutputLimitOptions(), ProgressResponseOptions()).shouldBeNull()
        store.loadAssembledStatus(projectDir, "foo/../leaked-build", OutputLimitOptions(), ProgressResponseOptions()).shouldBeNull()
    }

    @Test
    fun `loadArtifacts ignores symlinked record files`(@TempDir projectDir: File) {
        val buildId = "symlink-record"
        val recordDir = store.recordDirectory(projectDir, buildId).shouldNotBeNull()
        recordDir.mkdirs()
        val outside = File(projectDir, "outside-secret.txt").apply {
            writeText("TOP SECRET", StandardCharsets.UTF_8)
        }
        val outsideJson = File(projectDir, "outside.json").apply {
            writeText(
                encodeMcpJson(
                    GradleBuildResult(
                        buildId = buildId,
                        status = "succeeded",
                        finishedAt = "2026-06-14T10:01:00Z",
                    ),
                ),
                StandardCharsets.UTF_8,
            )
        }
        assumeSymbolicLink(File(recordDir, McpBuildRecordPaths.EVENTS_FILE), outside)
        assumeSymbolicLink(File(recordDir, McpBuildRecordPaths.STDOUT_LOG), outside)
        assumeSymbolicLink(File(recordDir, McpBuildRecordPaths.GRADLE_RESULT_FILE), outsideJson)
        File(recordDir, McpBuildRecordPaths.MCP_RESULT_FILE).writeText(
            encodeMcpJson(
                McpBuildResult(
                    buildId = buildId,
                    kind = "tasks",
                    tasks = listOf("build"),
                    testClasses = emptyList(),
                    projectDirectory = projectDir.absolutePath,
                    startedAt = "2026-06-14T10:00:00Z",
                    finishedAt = "2026-06-14T10:01:00Z",
                    status = "succeeded",
                    outcome = "SUCCESS",
                ),
            ),
            StandardCharsets.UTF_8,
        )

        val artifacts = store.loadArtifacts(projectDir, buildId).shouldNotBeNull()

        artifacts.events shouldBe emptyList()
        artifacts.stdout.text shouldBe ""
        artifacts.gradleResult.shouldBeNull()
        artifacts.mcpResult.shouldNotBeNull()
    }

    @Test
    fun `recordDirectory rejects symlinked records root outside project`(@TempDir projectDir: File) {
        val outsideRoot = File(projectDir.parentFile, "outside-mcp-builds-${System.nanoTime()}").apply { mkdirs() }
        val gradleDir = File(projectDir, ".gradle").apply { mkdirs() }
        val mcpBuildsLink = File(gradleDir, "mcp-builds")
        assumeSymbolicLink(mcpBuildsLink, outsideRoot)

        McpBuildRecordPaths.recordDirectory(projectDir, "escape-build") shouldBe null
        store.loadArtifacts(projectDir, "escape-build") shouldBe null
    }

    @Test
    fun `isSafeBuildId accepts uuid and rejects traversal`() {
        McpBuildRecordPaths.isSafeBuildId("550e8400-e29b-41d4-a716-446655440000") shouldBe true
        McpBuildRecordPaths.isSafeBuildId("disk-only-build") shouldBe true
        McpBuildRecordPaths.isSafeBuildId("../escape") shouldBe false
        McpBuildRecordPaths.isSafeBuildId("..") shouldBe false
        McpBuildRecordPaths.isSafeBuildId("build/id") shouldBe false
        McpBuildRecordPaths.isSafeBuildId("build\\id") shouldBe false
        McpBuildRecordPaths.isSafeBuildId("") shouldBe false
    }

    private fun assumeSymbolicLink(link: File, target: File) {
        try {
            Files.createSymbolicLink(link.toPath(), target.toPath())
        } catch (_: Exception) {
            assumeTrue(false, "symlinks not supported on this platform")
        }
    }

    @Test
    fun `listBuildIds returns persisted build directories`(@TempDir projectDir: File) {
        val olderId = "older-build"
        val newerId = "newer-build"
        store.writeMcpResultToDisk(
            projectDir,
            mcpBuildResult(
                buildId = olderId,
                projectDirectory = projectDir.absolutePath,
                startedAt = "2026-06-14T09:00:00Z",
                finishedAt = "2026-06-14T09:01:00Z",
            ),
        )
        store.writeMcpResultToDisk(
            projectDir,
            mcpBuildResult(
                buildId = newerId,
                projectDirectory = projectDir.absolutePath,
                startedAt = "2026-06-14T10:00:00Z",
                finishedAt = "2026-06-14T10:01:00Z",
            ),
        )
        val emptyRecordDir = store.recordDirectory(projectDir, "empty-build").shouldNotBeNull()
        emptyRecordDir.mkdirs()

        store.listBuildIds(projectDir).toSet() shouldBe setOf(olderId, newerId)
    }

    @Test
    fun `loadListSummary exposes taskPathInferred from persisted mcp result`(@TempDir projectDir: File) {
        val buildId = "inferred-listed-build"
        store.writeMcpResultToDisk(
            projectDir,
            mcpBuildResult(
                buildId = buildId,
                projectDirectory = projectDir.absolutePath,
                kind = "tests",
                tasks = listOf(":app:test"),
                testClasses = listOf("com.example.app.FooTest"),
                taskPath = ":app:test",
                taskPathInferred = true,
            ),
        )

        val summary = store.loadListSummary(projectDir, buildId).shouldNotBeNull()

        summary.taskPath shouldBe ":app:test"
        summary.taskPathInferred shouldBe true
    }

    @Test
    fun `loadListSummary resolves disk status from persistence contract`(@TempDir projectDir: File) {
        val buildId = "listed-build"
        store.writeMcpResultToDisk(
            projectDir,
            mcpBuildResult(buildId = buildId, projectDirectory = projectDir.absolutePath),
        )

        val summary = store.loadListSummary(projectDir, buildId).shouldNotBeNull()

        summary.buildId shouldBe buildId
        summary.status shouldBe "succeeded"
        summary.outcome shouldBe "SUCCESS"
        summary.recordSource shouldBe "disk"
        summary.tasks shouldBe listOf("build")
    }

    @Test
    fun `loadListSummary outcome follows Gradle terminal authority over stale MCP outcome`(@TempDir projectDir: File) {
        val buildId = "gradle-failed-build"
        store.writeGradleResultToDisk(
            projectDir,
            buildId,
            gradleBuildResult(
                buildId = buildId,
                status = "failed",
                finishedAt = TEST_ISO_FINISH,
                taskNames = listOf("build"),
            ),
        )
        store.writeMcpResultToDisk(
            projectDir,
            mcpBuildResult(
                buildId = buildId,
                projectDirectory = projectDir.absolutePath,
                status = "failed",
                outcome = "SUCCESS",
            ),
        )

        val summary = store.loadListSummary(projectDir, buildId).shouldNotBeNull()

        summary.status shouldBe "failed"
        summary.outcome shouldBe "FAILED"
    }
    @Test
    fun `mergeRecoveredProblemsIntoFailures keeps test failures written after the initial read`(
        @TempDir projectDir: File,
    ) {
        val buildId = "failures-reread"
        val recordDir = File(projectDir, ".gradle/mcp-builds/$buildId").apply { mkdirs() }
        // The configuration-cache recorder wrote its shutdown test failures
        // after the status read's initial snapshot; merging recovered
        // problems must not drop them.
        File(recordDir, McpBuildRecordPaths.GRADLE_FAILURES_FILE).writeText(
            encodeMcpJson(
                GradleBuildFailures(
                    testFailures = listOf(
                        FailedTestSnapshot(
                            className = "com.example.FooTest",
                            methodName = "bar",
                            displayName = "com.example.FooTest.bar",
                            failureMessage = "boom",
                        ),
                    ),
                ),
            ),
        )

        val updated = store.mergeRecoveredProblemsIntoFailures(
            recordDir,
            listOf(
                BuildProblemSnapshot(
                    label = "Cannot find symbol",
                    details = "cannot find symbol",
                    severity = "error",
                ),
            ),
        )

        updated.testFailures.single().methodName shouldBe "bar"
        updated.problems.single().label shouldBe "Cannot find symbol"
        val reread = decodeMcpJson<GradleBuildFailures>(
            File(recordDir, McpBuildRecordPaths.GRADLE_FAILURES_FILE).readText(),
        )
        reread.testFailures.single().methodName shouldBe "bar"
        reread.problems.single().label shouldBe "Cannot find symbol"
    }

    private fun staleRunningArtifacts(projectDir: File): PersistedBuildArtifacts {
        val buildId = "stale-running-direct"
        val recordDir = File(projectDir, ".gradle/mcp-builds/" + buildId).apply { mkdirs() }
        return PersistedBuildArtifacts(
            recordDir = recordDir,
            gradleResult = gradleBuildResult(
                buildId = buildId,
                status = "running",
                startedAt = "2026-06-14T10:00:00Z",
                taskNames = listOf("compileJava"),
            ),
            mcpResult = null,
            stdout = com.example.gradle.mcp.build.CapturedStreamSnapshot("", 0),
            stderr = com.example.gradle.mcp.build.CapturedStreamSnapshot("", 0),
            events = listOf(
                DiskBuildEvent("2026-06-14T10:01:00Z", "TASK_FAIL", ":compileJava", "Compilation failed"),
            ),
            eventsLastModified = Instant.parse("2026-06-14T10:01:00Z"),
        )
    }

    private fun writeProblemsReport(projectDir: File, modifiedAt: String) {
        val reportDir = File(projectDir, "build/reports/problems").apply { mkdirs() }
        File(reportDir, "problems-report.html").writeText(
            """
            <html><body>
            <script type="application/json" id="diagnostics">
            [{"problemId":[{"displayName":"Incompatible types"}],"severity":"ERROR","problemDetails":"incompatible types"}]
            </script>
            </body></html>
            """.trimIndent(),
        )
        File(reportDir, "problems-report.html").setLastModified(Instant.parse(modifiedAt).toEpochMilli())
    }
}

