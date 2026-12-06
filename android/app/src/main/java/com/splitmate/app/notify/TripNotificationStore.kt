package com.splitmate.app.notify

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Step 5: what the background check remembers between runs (SharedPreferences):
 * the "already seen" state, the last change stamp per trip, and the on/off switch.
 */
class TripNotificationStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_ENABLED, value).apply()

    /** True once the app has asked for the Android notification permission (it asks only once). */
    var permissionAsked: Boolean
        get() = prefs.getBoolean(KEY_PERMISSION_ASKED, false)
        set(value) = prefs.edit().putBoolean(KEY_PERMISSION_ASKED, value).apply()

    fun changeStamp(groupId: String): Long = prefs.getLong("$KEY_STAMP_PREFIX$groupId", 0L)

    fun setChangeStamp(groupId: String, stamp: Long) {
        prefs.edit().putLong("$KEY_STAMP_PREFIX$groupId", stamp).apply()
    }

    /** Null until the first check has run (nothing is announced on that first run). */
    fun seen(): SeenState? {
        val raw = prefs.getString(KEY_SEEN, null) ?: return null
        return runCatching { decode(JSONObject(raw)) }.getOrNull()
    }

    fun saveSeen(state: SeenState) {
        prefs.edit().putString(KEY_SEEN, encode(state).toString()).apply()
    }

    companion object {
        private const val PREFS_NAME = "splitmate_trip_notifications"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_PERMISSION_ASKED = "permission_asked"
        private const val KEY_SEEN = "seen_v1"
        private const val KEY_STAMP_PREFIX = "stamp|"

        internal fun encode(state: SeenState): JSONObject = JSONObject().apply {
            put("groups", JSONArray(state.groupIds.toList()))
            put("ended", JSONArray(state.endedGroupIds.toList()))
            put("expenses", JSONObject().apply { state.expenseIds.forEach { (g, ids) -> put(g, JSONArray(ids.toList())) } })
            put("settlements", JSONObject().apply { state.settlementIds.forEach { (g, ids) -> put(g, JSONArray(ids.toList())) } })
        }

        internal fun decode(obj: JSONObject): SeenState {
            fun set(arr: JSONArray?): Set<String> {
                if (arr == null) return emptySet()
                val out = LinkedHashSet<String>()
                for (i in 0 until arr.length()) out.add(arr.optString(i))
                return out
            }
            fun map(o: JSONObject?): Map<String, Set<String>> {
                if (o == null) return emptyMap()
                val out = LinkedHashMap<String, Set<String>>()
                val keys = o.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    out[k] = set(o.optJSONArray(k))
                }
                return out
            }
            return SeenState(
                groupIds = set(obj.optJSONArray("groups")),
                expenseIds = map(obj.optJSONObject("expenses")),
                settlementIds = map(obj.optJSONObject("settlements")),
                endedGroupIds = set(obj.optJSONArray("ended"))
            )
        }
    }
}
