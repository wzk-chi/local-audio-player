package com.localaudio.player.data.library

import android.content.ContentValues
import com.localaudio.player.data.database.AudioDatabase
import com.localaudio.player.data.hash.CONTENT_HASH_ALGORITHM
import com.localaudio.player.data.settings.MILLIS_PER_DAY

data class PlaybackMemory(
    val positionMs: Long,
    val lastPlayedAtMs: Long,
    val contentHash: String?,
)

/** Synchronously persists per-audio resume positions in the audio library table. */
class PlaybackMemoryRepository(
    private val database: AudioDatabase,
) {
    fun read(audioKey: String): PlaybackMemory? = runCatching {
        database.readableDatabase.query(
            AudioDatabase.TABLE_AUDIO_ITEMS,
            arrayOf(
                AudioDatabase.COLUMN_MEMORY_POSITION_MS,
                AudioDatabase.COLUMN_LAST_PLAYED_AT_MS,
                AudioDatabase.COLUMN_CONTENT_HASH_ALGORITHM,
                AudioDatabase.COLUMN_CONTENT_HASH,
            ),
            "${AudioDatabase.COLUMN_URI} = ?",
            arrayOf(audioKey),
            null,
            null,
            null,
            "1",
        ).use { cursor ->
            if (!cursor.moveToFirst() ||
                cursor.isNull(0) ||
                cursor.isNull(1)
            ) {
                null
            } else {
                PlaybackMemory(
                    positionMs = cursor.getLong(0).coerceAtLeast(0L),
                    lastPlayedAtMs = cursor.getLong(1),
                    contentHash = cursor.getString(3).takeIf {
                        !it.isNullOrBlank() && cursor.getString(2) == CONTENT_HASH_ALGORITHM
                    },
                )
            }
        }
    }.getOrNull()

    fun save(audioKey: String, positionMs: Long, lastPlayedAtMs: Long) {
        val values = ContentValues().apply {
            put(AudioDatabase.COLUMN_MEMORY_POSITION_MS, positionMs.coerceAtLeast(0L))
            put(AudioDatabase.COLUMN_LAST_PLAYED_AT_MS, lastPlayedAtMs)
        }
        database.writableDatabase.update(
            AudioDatabase.TABLE_AUDIO_ITEMS,
            values,
            "${AudioDatabase.COLUMN_URI} = ?",
            arrayOf(audioKey),
        )
    }

    fun clear(audioKey: String) {
        val values = ContentValues().apply {
            putNull(AudioDatabase.COLUMN_MEMORY_POSITION_MS)
            putNull(AudioDatabase.COLUMN_LAST_PLAYED_AT_MS)
        }
        database.writableDatabase.update(
            AudioDatabase.TABLE_AUDIO_ITEMS,
            values,
            "${AudioDatabase.COLUMN_URI} = ?",
            arrayOf(audioKey),
        )
    }

    fun clearAll() {
        val values = ContentValues().apply {
            putNull(AudioDatabase.COLUMN_MEMORY_POSITION_MS)
            putNull(AudioDatabase.COLUMN_LAST_PLAYED_AT_MS)
        }
        database.writableDatabase.update(
            AudioDatabase.TABLE_AUDIO_ITEMS,
            values,
            null,
            null,
        )
    }

    fun move(oldAudioKey: String, newAudioKey: String) {
        if (oldAudioKey == newAudioKey) return
        val memory = read(oldAudioKey) ?: return
        val values = ContentValues().apply {
            put(AudioDatabase.COLUMN_MEMORY_POSITION_MS, memory.positionMs)
            put(AudioDatabase.COLUMN_LAST_PLAYED_AT_MS, memory.lastPlayedAtMs)
        }
        val updated = database.writableDatabase.update(
            AudioDatabase.TABLE_AUDIO_ITEMS,
            values,
            "${AudioDatabase.COLUMN_URI} = ?",
            arrayOf(newAudioKey),
        )
        if (updated > 0) clear(oldAudioKey)
    }

    fun clearExpired(nowMs: Long, expirationDays: Long): Int {
        if (expirationDays <= 0L || expirationDays > Long.MAX_VALUE / MILLIS_PER_DAY) return 0
        val expirationMs = expirationDays * MILLIS_PER_DAY
        if (nowMs <= expirationMs) return 0
        val values = ContentValues().apply {
            putNull(AudioDatabase.COLUMN_MEMORY_POSITION_MS)
            putNull(AudioDatabase.COLUMN_LAST_PLAYED_AT_MS)
        }
        return database.writableDatabase.update(
            AudioDatabase.TABLE_AUDIO_ITEMS,
            values,
            "${AudioDatabase.COLUMN_MEMORY_POSITION_MS} IS NOT NULL AND " +
                "${AudioDatabase.COLUMN_LAST_PLAYED_AT_MS} IS NOT NULL AND " +
                "${AudioDatabase.COLUMN_LAST_PLAYED_AT_MS} <= ?",
            arrayOf((nowMs - expirationMs).toString()),
        )
    }
}
