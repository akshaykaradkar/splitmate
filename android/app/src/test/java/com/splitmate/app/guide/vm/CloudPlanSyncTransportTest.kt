package com.splitmate.app.guide.vm

import com.splitmate.app.FakeCloudLedgerGateway
import com.splitmate.app.FakeCloudServer
import com.splitmate.app.data.cloud.CloudLedgerGateway
import com.splitmate.app.data.guide.CoordinatePrecision
import com.splitmate.app.data.guide.StayPin
import com.splitmate.app.data.guide.TripGuideRepository
import com.splitmate.app.data.guide.sync.CloudPlanSyncTransport
import com.splitmate.app.data.guide.sync.NtfyPlanMessage
import com.splitmate.app.guide.vm.GuideVmFixtures.GROUP
import com.splitmate.app.guide.vm.GuideVmFixtures.HAMPI_QID
import com.splitmate.app.guide.vm.GuideVmFixtures.MEMBER
import com.splitmate.app.guide.vm.GuideVmFixtures.NOW
import com.splitmate.app.guide.vm.GuideVmFixtures.REV_1
import com.splitmate.app.guide.vm.GuideVmFixtures.STAY_LOC
import com.splitmate.app.guide.vm.GuideVmFixtures.hemakuta
import com.splitmate.app.guide.vm.GuideVmFixtures.manifest
import com.splitmate.app.guide.vm.GuideVmFixtures.virupaksha
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
@DisplayName("rc33: the shared trip plan travels through Firebase")
class CloudPlanSyncTransportTest {

    private val dispatcher = StandardTestDispatcher()
    private val server = FakeCloudServer()

    /** One phone: its own local plan store, its own old-topic stand-in, its own Firebase connection. */
    private inner class Phone(uid: String?, legacyWorks: Boolean = false) {
        val g = GuideTestGraph(dispatcher)
        val gateway: CloudLedgerGateway? = uid?.let { FakeCloudLedgerGateway(server, it) }
        val transport = CloudPlanSyncTransport(
            legacy = g.transport.also { if (!legacyWorks) it.publishResult = null },
            cloud = { gateway },
            shareStayForGroup = { gid -> g.store.isShareStay(gid) },
            nowMs = { g.now }
        )
        val repo = TripGuideRepository(
            g.content, g.nearby, g.stayResolver, g.geocoder, g.store, transport, g.flags,
            clock = { g.now }, cpuDispatcher = dispatcher
        )
    }

    private fun serverPlanJson(): String? = server.records(GROUP)[CloudPlanSyncTransport.PLAN_PATH]?.fields?.get("j") as? String

    @Test
    fun `PL_01 a plan made on one phone reaches the other through Firebase with the old topic down`() = runTest(dispatcher) {
        val a = Phone("uid_a")
        val b = Phone("uid_b")
        a.repo.setDestination(GROUP, HAMPI_QID, REV_1, MEMBER)
        a.repo.togglePin(GROUP, virupaksha.id, MEMBER)

        assertTrue(a.repo.publishIfNeeded(GROUP), "Firebase alone must be enough to count as published")
        assertFalse(a.g.local.manifests.value.getValue(GROUP).pendingPush)
        assertTrue(serverPlanJson()!!.contains(HAMPI_QID))

        assertTrue(b.transport.hasUnseenCloudPlan(GROUP))
        val merged = b.repo.syncPlan(GROUP, emptySet())!!
        assertEquals(HAMPI_QID, merged.destinationQid)
        assertTrue(virupaksha.id in merged.pinned)
        assertFalse(b.transport.hasUnseenCloudPlan(GROUP))
    }

    @Test
    fun `PL_02 the phone that receives a plan does not upload it back`() = runTest(dispatcher) {
        val a = Phone("uid_a")
        val b = Phone("uid_b")
        a.repo.setDestination(GROUP, HAMPI_QID, REV_1, MEMBER)
        a.repo.publishIfNeeded(GROUP)
        server.resetWriteCount()

        b.repo.syncPlan(GROUP, emptySet())
        assertFalse(b.repo.publishIfNeeded(GROUP))
        assertNull(b.repo.syncPlan(GROUP, emptySet()), "An already merged plan is not merged again")
        assertTrue(b.transport.fetchAll(GROUP, null).isEmpty())
        assertEquals(0, server.writeCount)
    }

    @Test
    fun `PL_03 an unchanged plan is not written to Firebase a second time`() = runTest(dispatcher) {
        val a = Phone("uid_a")
        val m = manifest(pinned = mapOf(virupaksha.id to NOW))
        assertEquals("", a.transport.publish(GROUP, m))
        server.resetWriteCount()
        assertEquals("", a.transport.publish(GROUP, m))
        assertEquals(0, server.writeCount)
    }

    @Test
    fun `PL_04 signed out the plan uses the old topic only and nothing is written to Firebase`() = runTest(dispatcher) {
        val a = Phone(uid = null, legacyWorks = true)
        a.repo.setDestination(GROUP, HAMPI_QID, REV_1, MEMBER)
        assertTrue(a.repo.publishIfNeeded(GROUP))
        assertEquals(1, a.g.transport.published.size)
        assertNull(serverPlanJson())
        assertFalse(a.transport.hasUnseenCloudPlan(GROUP))
    }

    @Test
    fun `PL_05 with both ways failing the plan stays waiting to be sent`() = runTest(dispatcher) {
        val a = Phone("uid_a")
        server.failingPaths += CloudPlanSyncTransport.PLAN_PATH
        a.repo.setDestination(GROUP, HAMPI_QID, REV_1, MEMBER)
        assertFalse(a.repo.publishIfNeeded(GROUP))
        assertTrue(a.g.local.manifests.value.getValue(GROUP).pendingPush)
        assertNull(serverPlanJson())
    }

    @Test
    fun `PL_06 two phones editing at once both keep both changes`() = runTest(dispatcher) {
        val a = Phone("uid_a")
        val b = Phone("uid_b")
        a.repo.setDestination(GROUP, HAMPI_QID, REV_1, MEMBER)
        a.repo.publishIfNeeded(GROUP)
        b.repo.syncPlan(GROUP, emptySet())

        a.repo.togglePin(GROUP, virupaksha.id, MEMBER)
        b.repo.togglePin(GROUP, hemakuta.id, "9123456789")
        assertTrue(a.repo.publishIfNeeded(GROUP))
        assertTrue(b.repo.publishIfNeeded(GROUP), "B overwrites the server copy without having seen A's pin")
        assertFalse(serverPlanJson()!!.contains(virupaksha.id))

        val onA = a.repo.syncPlan(GROUP, emptySet())!!
        assertTrue(virupaksha.id in onA.pinned && hemakuta.id in onA.pinned)
        assertTrue(a.repo.publishIfNeeded(GROUP), "A uploads the merged plan because the server copy lacked its pin")

        server.resetWriteCount()
        b.g.now += 2_000L
        val onB = b.repo.syncPlan(GROUP, emptySet())!!
        assertTrue(virupaksha.id in onB.pinned && hemakuta.id in onB.pinned)
        assertFalse(b.repo.publishIfNeeded(GROUP))
        assertEquals(0, server.writeCount, "Both phones agree, so nothing more is uploaded")
    }

    @Test
    fun `PL_07 the stay location is not uploaded unless sharing is switched on`() = runTest(dispatcher) {
        val a = Phone("uid_a")
        val withStay = manifest().copy(
            stay = StayPin(STAY_LOC, "Secret Homestay", CoordinatePrecision.EXACT, MEMBER, NOW)
        )
        assertEquals("", a.transport.publish(GROUP, withStay))
        assertFalse(serverPlanJson()!!.contains("Secret Homestay"))
    }

    @Test
    fun `PL_08 a Firebase plan never moves the old topic's cursor and old messages still arrive`() = runTest(dispatcher) {
        val a = Phone("uid_a")
        val b = Phone("uid_b")
        a.transport.publish(GROUP, manifest(pinned = mapOf(virupaksha.id to NOW)))
        b.g.transport.inbox = listOf(NtfyPlanMessage(manifest(pinned = mapOf(hemakuta.id to NOW)), "m1", NOW / 1000))

        val merged = b.repo.syncPlan(GROUP, emptySet())!!
        assertTrue(virupaksha.id in merged.pinned && hemakuta.id in merged.pinned)
        assertEquals("m1", b.g.local.manifests.value.getValue(GROUP).lastSyncMessageId)
    }
}
