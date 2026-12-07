package com.splitmate.app.data.guide.sync

import com.splitmate.app.data.cloud.CloudLedgerGateway
import com.splitmate.app.data.cloud.CloudRecord
import com.splitmate.app.data.guide.PlanManifest
import com.splitmate.app.data.guide.PlanSyncTransport
import kotlinx.coroutines.CancellationException
import java.util.concurrent.ConcurrentHashMap

/** One plan read from the server ([messageId] is always "" for Firebase; time in epoch seconds). */
data class PlanSyncMessage(val manifest: PlanManifest, val messageId: String, val timeEpochSec: Long)

/**
 * The shared trip plan travels through Firebase (rc33; the only way since rc34).
 *
 * The plan is one record per trip, `groups/{gid}/extras/plan` (`j` = compact plan JSON). It rides
 * on the listener the money sync already keeps open for the trip, so reading it costs no extra
 * Firestore reads. A phone that is signed out, or not attached to the trip yet, gets nothing from
 * here and keeps its plan waiting until it can upload.
 *
 * The record holds only the latest plan, so two phones editing at once overwrite each other on the
 * server. Nothing is lost: each phone merges what it reads into its own copy and uploads the merged
 * plan again when its copy has something the server copy lacks.
 */
class CloudPlanSyncTransport(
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

    override suspend fun fetchAll(groupId: String, sinceMessageId: String?): List<PlanSyncMessage> {
        val json = cloudPlanJson(groupId) ?: return emptyList()
        if (seenJson[groupId] == json) return emptyList()
        val manifest = PlanManifestCodec.decode(json) ?: return emptyList()
        seenJson[groupId] = json
        return listOf(PlanSyncMessage(manifest, "", nowMs() / 1000L))
    }

    /** Returns "" when the server accepted the plan (or already holds it), null when it could not be saved. */
    override suspend fun publish(groupId: String, manifest: PlanManifest): String? {
        val gateway = cloud() ?: return null
        return try {
            val json = PlanManifestCodec.encode(manifest, shareStayForGroup(groupId)).json
            if (cloudPlanJson(groupId) == json) {
                seenJson[groupId] = json
                return ""
            }
            val failed = gateway.writeRecords(groupId, listOf(CloudRecord(PLAN_PATH, mapOf("j" to json))))
            if (failed.isEmpty()) {
                seenJson[groupId] = json
                ""
            } else {
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val PLAN_PATH = "extras/plan"
    }
}
