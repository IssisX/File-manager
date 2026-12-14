package com.issisx.filemanager

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persists per-account recent Google Drive destinations and transfer preferences.
 * Never stores OAuth tokens or secrets.
 */
object DriveDestinationStore {
    private const val PREFS_NAME = "drive_prefs"
    private const val KEY_MIRROR = "mirror_folders"
    private const val KEY_PROMPT_DELETE = "move_mode_prompt_delete"
    private const val KEY_RECENTS_PREFIX = "recent_destinations_"
    private const val MAX_RECENTS = 6

    data class Destination(
        val id: String,
        val name: String,
        val lastUsedAt: Long = 0L
    ) {
        val isRoot: Boolean get() = id.isBlank()
        fun displayName(): String = name.ifBlank { if (isRoot) "My Drive" else "Selected folder" }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun recentsKey(accountId: String): String {
        val clean = accountId.trim().ifEmpty { "default" }
        return KEY_RECENTS_PREFIX + clean
    }

    fun mirrorFolders(context: Context): Boolean = prefs(context).getBoolean(KEY_MIRROR, false)

    fun setMirrorFolders(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_MIRROR, enabled).apply()
    }

    fun promptDeleteAfterVerify(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PROMPT_DELETE, true)

    fun setPromptDeleteAfterVerify(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_PROMPT_DELETE, enabled).apply()
    }

    fun recentDestinations(context: Context, accountId: String): List<Destination> {
        val raw = prefs(context).getString(recentsKey(accountId), null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id").trim()
                    val name = o.optString("name").trim().ifEmpty { if (id.isEmpty()) "My Drive" else "Selected folder" }
                    val ts = o.optLong("ts", 0L)
                    add(Destination(id = id, name = name, lastUsedAt = ts))
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun lastDestination(context: Context, accountId: String): Destination? =
        recentDestinations(context, accountId).firstOrNull()

    fun recordDestination(context: Context, accountId: String, id: String, name: String) {
        val normId = id.trim()
        val normName = name.trim().ifEmpty { if (normId.isEmpty()) "My Drive" else "Selected folder" }
        val now = System.currentTimeMillis()
        val existing = recentDestinations(context, accountId).filterNot { it.id == normId }
        val updated = (listOf(Destination(normId, normName, now)) + existing).take(MAX_RECENTS)
        val arr = JSONArray()
        for (item in updated) {
            arr.put(
                JSONObject()
                    .put("id", item.id)
                    .put("name", item.name)
                    .put("ts", item.lastUsedAt)
            )
        }
        prefs(context).edit().putString(recentsKey(accountId), arr.toString()).apply()
    }

    fun removeDestination(context: Context, accountId: String, id: String) {
        val normId = id.trim()
        val updated = recentDestinations(context, accountId).filterNot { it.id == normId }
        val arr = JSONArray()
        for (item in updated) {
            arr.put(
                JSONObject()
                    .put("id", item.id)
                    .put("name", item.name)
                    .put("ts", item.lastUsedAt)
            )
        }
        prefs(context).edit().putString(recentsKey(accountId), arr.toString()).apply()
    }
}
