package com.splitmate.app.data.guide.sync

import com.splitmate.app.data.cloud.CloudLedgerGateway
import com.splitmate.app.data.cloud.CloudRecord
import com.splitmate.app.data.guide.PlanManifest
import com.splitmate.app.data.guide.PlanSyncTransport
import kotlinx.coroutines.CancellationException
import java.util.concurrent.ConcurrentHashMap

/**
 * rc33: the shared trip plan also travels through Firebase, next to the old plan topic.
 *
 * The plan is one record per trip, `groups/{gid}/extras/plan` (`j` = the same compact JSON the old
 * topic carries). It rides on the listener the money sync already keeps open for the trip, so
 * reading it costs no extra Firestore reads. A phone that is signed out, or not attached to the
 * trip yet, simply gets nothing from here and keeps using the old topic alone.
 *
 * The record holds only the latest plan, so two phones editing at once overwrite each other on the
 * server. Nothing is lost: each phone merges what it reads into its own copy and uploads the merged
 * plan again when its copy has something the server copy lacks.
 */
class CloudPlanSyncTransport(
    private val legacy: PlanSyncTransport,
    private val cloud: () -> CloudLedgerGateway?,
    private val shareStayForGroup: suspend (String) -> Boolean = { false },
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) : PlanSyncTransport {

    /** Per trip: the server plan this phone has already merged (or uploaded itself). */
    private val seenJson = ConcurrentHashMap<String, String>()

    /** The server-confirmed plan JSON, or null when signed out, offline, not attached, or none saved. */
    fun cloudPlanJson(groupId: String): String? = try {
        (cloud()?.confirmedRecords(groupId)?.get(PLAN_PATH)?.fields?.get("j") as? String)
            ?.takeIf { it.isNotBlank() }
    } catch (_: Exception) {
        null
    }

    /** True when the server holds a plan this phone has not merged yet. */
    fun hasUnseenCloudPlan(groupId: String): Boolean {
        val json = cloudPlanJson(groupId) ?: return false
        return seenJson[groupId] != json
    }

    override suspend fun fetchAll(groupId: String, sinceMessageId: String?): List<NtfyPlanMessage> {
        val fromLegacy = legacy.fetchAll(groupId, sinceMessageId)
        val json = cloudPlanJson(groupId) ?: return fromLegacy
        if (seenJson[groupId] == json) return fromLegacy
        val manifest = PlanManifestCodec.decode(json) ?: return fromLegacy
        seenJson[groupId] = json
        // Empty message id: the old topic's cursor must not move for a Firebase read.
        val time = maxOf(nowMs() / 1000L, fromLegacy.lastOrNull()?.timeEpochSec ?: 0L)
        return fromLegacy + NtfyPlanMessage(manifest, "", time)
    }

    override suspend fun publish(groupId: String, manifest: PlanManifest): String? {
        val legacyId = legacy.publish(groupId, manifest)
        val cloudOk = publishToCloud(groupId, manifest)
        return legacyId ?: if (cloudOk) "" else null
    }

    private suspend fun publishToCloud(groupId: String, manifest: PlanManifest): Boolean {
        val gateway = cloud() ?: return false
        return try {
            val json = PlanManifestCodec.encode(manifest, shareStayForGroup(groupId)).json
            if (cloudPlanJson(groupId) == json) {
                seenJson[groupId] = json
                return true
            }
            val failed = gateway.writeRecords(groupId, listOf(CloudRecord(PLAN_PATH, mapOf("j" to json))))
            if (failed.isEmpty()) seenJson[groupId] = json
            failed.isEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        const val PLAN_PATH = "extras/plan"
    }
}
