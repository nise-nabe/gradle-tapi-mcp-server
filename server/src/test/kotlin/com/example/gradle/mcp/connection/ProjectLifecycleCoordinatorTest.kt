package com.example.gradle.mcp.connection

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ProjectLifecycleCoordinatorTest {
    @Test
    fun `project close drains only leases from the closing generation`(@TempDir project: File) {
        val coordinator = ProjectLifecycleCoordinator()
        var oldCancelled = false
        var replacementCancelled = false
        val oldLease = coordinator.tryAcquire(
            project,
            ProjectLifecycleCoordinator.LeaseKind.CONNECTION,
            onCancel = { oldCancelled = true },
        )
        oldLease shouldNotBe null

        val ticket = coordinator.beginClose(project)
        ticket shouldNotBe null
        coordinator.tryAcquire(project, ProjectLifecycleCoordinator.LeaseKind.CONNECTION) shouldBe null

        coordinator.cancelActive(ticket!!)
        oldCancelled shouldBe true

        coordinator.resumeAdmissions(ticket)
        val replacementLease = coordinator.tryAcquire(
            project,
            ProjectLifecycleCoordinator.LeaseKind.CONNECTION,
            onCancel = { replacementCancelled = true },
        )
        replacementLease shouldNotBe null

        var closeRan = false
        coordinator.closeWhenDrained(ticket) { closeRan = true } shouldBe false
        replacementLease!!.close()
        closeRan shouldBe false
        replacementCancelled shouldBe false

        oldLease!!.close()
        closeRan shouldBe true

        val nextLease = coordinator.tryAcquire(project, ProjectLifecycleCoordinator.LeaseKind.CONNECTION)
        nextLease shouldNotBe null
        nextLease!!.close()
    }

    @Test
    fun `global close drains only leases from the closing global generation`(@TempDir project: File) {
        val coordinator = ProjectLifecycleCoordinator()
        val oldLease = coordinator.tryAcquire(project, ProjectLifecycleCoordinator.LeaseKind.CONNECTION)
        oldLease shouldNotBe null

        val ticket = coordinator.beginClose(null)
        ticket shouldNotBe null
        coordinator.resumeAdmissions(ticket!!)
        val replacementLease = coordinator.tryAcquire(project, ProjectLifecycleCoordinator.LeaseKind.CONNECTION)
        replacementLease shouldNotBe null

        var closeRan = false
        coordinator.closeWhenDrained(ticket) { closeRan = true } shouldBe false
        replacementLease!!.close()
        closeRan shouldBe false

        oldLease!!.close()
        closeRan shouldBe true
    }

    @Test
    fun `build admission drain does not wait for unrelated connection leases`(@TempDir project: File) {
        val coordinator = ProjectLifecycleCoordinator()
        val connectionLease = coordinator.tryAcquire(project, ProjectLifecycleCoordinator.LeaseKind.CONNECTION)
        val admissionLease = coordinator.tryAcquire(project, ProjectLifecycleCoordinator.LeaseKind.BUILD_ADMISSION)
        connectionLease shouldNotBe null
        admissionLease shouldNotBe null

        val ticket = coordinator.beginClose(project)
        ticket shouldNotBe null
        coordinator.awaitDrained(
            ticket!!,
            kinds = setOf(ProjectLifecycleCoordinator.LeaseKind.BUILD_ADMISSION),
            timeoutMs = 20,
        ) shouldBe false

        admissionLease!!.close()
        coordinator.awaitDrained(
            ticket,
            kinds = setOf(ProjectLifecycleCoordinator.LeaseKind.BUILD_ADMISSION),
            timeoutMs = 1_000,
        ) shouldBe true

        connectionLease!!.close()
    }

    @Test
    fun `connection close drain does not wait for independent connect leases`(@TempDir project: File) {
        val coordinator = ProjectLifecycleCoordinator()
        val connectionLease = coordinator.tryAcquire(project, ProjectLifecycleCoordinator.LeaseKind.CONNECTION)
        val connectLease = coordinator.tryAcquire(project, ProjectLifecycleCoordinator.LeaseKind.CONNECT)
        connectionLease shouldNotBe null
        connectLease shouldNotBe null

        val ticket = coordinator.beginClose(project)
        ticket shouldNotBe null

        var closeRan = false
        coordinator.closeWhenDrained(
            ticket!!,
            kinds = setOf(ProjectLifecycleCoordinator.LeaseKind.CONNECTION),
        ) { closeRan = true } shouldBe false

        connectionLease!!.close()
        closeRan shouldBe true

        connectLease!!.close()
    }

    @Test
    fun `terminal close permanently rejects new admissions`(@TempDir project: File) {
        val coordinator = ProjectLifecycleCoordinator()
        val ticket = coordinator.beginClose(null, terminal = true)
        ticket shouldNotBe null

        coordinator.tryAcquire(project, ProjectLifecycleCoordinator.LeaseKind.CONNECTION) shouldBe null
        coordinator.closeWhenDrained(ticket!!) { } shouldBe true
        coordinator.tryAcquire(project, ProjectLifecycleCoordinator.LeaseKind.CONNECT) shouldBe null
    }

    @Test
    fun `closing project generation stays fenced until admissions resume`(@TempDir project: File) {
        val coordinator = ProjectLifecycleCoordinator()
        val oldLease = coordinator.tryAcquire(project, ProjectLifecycleCoordinator.LeaseKind.CONNECTION)
        oldLease shouldNotBe null

        val ticket = coordinator.beginClose(project)
        ticket shouldNotBe null
        oldLease!!.close()

        coordinator.tryAcquire(project, ProjectLifecycleCoordinator.LeaseKind.CONNECTION) shouldBe null

        coordinator.resumeAdmissions(ticket!!)
        val replacementLease = coordinator.tryAcquire(project, ProjectLifecycleCoordinator.LeaseKind.CONNECTION)
        replacementLease shouldNotBe null
        replacementLease!!.close()
    }

    @Test
    fun `abandoned project close restores the pre-close generation`(@TempDir project: File) {
        val coordinator = ProjectLifecycleCoordinator()
        val ticket = coordinator.beginClose(project)
        ticket shouldNotBe null
        coordinator.tryAcquire(project, ProjectLifecycleCoordinator.LeaseKind.CONNECTION) shouldBe null

        coordinator.abandonClose(ticket!!)

        val lease = coordinator.tryAcquire(project, ProjectLifecycleCoordinator.LeaseKind.CONNECTION)
        lease shouldNotBe null
        lease!!.close()
    }
}
