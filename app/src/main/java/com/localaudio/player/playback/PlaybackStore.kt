package com.localaudio.player.playback

import android.content.Context
import com.localaudio.player.data.model.AudioItem
import com.localaudio.player.data.model.AudioItemJson
import org.json.JSONArray
import org.json.JSONObject

data class PlaybackSnapshot(
    val queue: List<AudioItem>,
    val currentIndex: Int,
)

/** The queue survives restarts independently of the optional per-track position memory. */
class PlaybackStore(context: Context) {
    private val preferences = context.getSharedPreferences("local_audio", Context.MODE_PRIVATE)

    fun readSnapshot(): PlaybackSnapshot? = runCatching {
        val value = preferences.getString(KEY_PLAYBACK_SNAPSHOT, null)
        if (value.isNullOrBlank()) return@runCatching null
        val json = JSONObject(value)
        val array = json.getJSONArray("queue")
        if (array.length() == 0) return@runCatching null
        PlaybackSnapshot(
            queue = (0 until array.length()).map { index ->
                AudioItemJson.decode(array.getJSONObject(index))
            },
            currentIndex = json.optInt("index", 0).coerceIn(0, array.length() - 1),
        )
    }.getOrNull()

    fun writeSnapshot(snapshot: PlaybackSnapshot) {
        val queue = JSONArray()
        snapshot.queue.forEach { item ->
            queue.put(AudioItemJson.encode(item))
        }
        preferences.edit()
            .putString(
                KEY_PLAYBACK_SNAPSHOT,
                JSONObject()
                    .put("queue", queue)
                    .put("index", snapshot.currentIndex)
                    .toString(),
            )
            .apply()
    }

    fun clearSnapshot() {
        preferences.edit()
            .remove(KEY_PLAYBACK_SNAPSHOT)
            .apply()
    }

    private companion object {
        const val KEY_PLAYBACK_SNAPSHOT = "playback_snapshot"
    }
}
