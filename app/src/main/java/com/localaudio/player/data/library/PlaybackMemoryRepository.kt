package com.localaudio.player.data.library

import android.content.ContentValues
import com.localaudio.player.data.database.AudioDatabase
import com.localaudio.player.data.hash.CONTENT_HASH_ALGORITHM
import com.localaudio.player.data.model.AudioItem
import com.localaudio.player.data.settings.MEMORY_POSITION_THRESHOLD_MS
import com.localaudio.player.data.settings.MEMORY_RESUME_OVERLAP_MS
import com.localaudio.player.data.settings.MILLIS_PER_DAY

data class PlaybackMemory(
    val positionMs: Long,
    val lastPlayedAtMs: Long,
    val contentHash: String?,
) {
    fun matches(item: AudioItem): Boolean =
        contentHash == null || item.contentHash == null || contentHash == item.contentHash
}

/** Synchronously persists per-audio resume positions in the audio library table. */
class PlaybackMemoryRepository(
    private val database: AudioDatabase,
) {
    fun resumePosition(item: AudioItem, expirationDays: Long): Long {
        val key = item.uri.toString()
        val memory = read(key) ?: return 0L
        if (!memory.matches(item) || !canResume(memory.positionMs, item.durationMs) ||
            memory.lastPlayedAtMs <= expirationCutoff(System.currentTimeMillis(), expirationDays)
        ) {
            clear(key)
            return 0L
        }
        return (memory.positionMs - MEMORY_RESUME_OVERLAP_MS).coerceAtLeast(0L)
    }

    private fun canResume(positionMs: Long, durationMs: Long): Boolean =
        positionMs > MEMORY_POSITION_THRESHOLD_MS && (durationMs <= 0L || positionMs < durationMs)

    private fun read(audioKey: String): PlaybackMemory? = runCatching {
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

    fun save(audioKey: String, positionMs: Long, durationMs: Long) {
        if (!canResume(positionMs, durationMs)) {
            clear(audioKey)
            return
        }
        val values = ContentValues().apply {
            put(AudioDatabase.COLUMN_MEMORY_POSITION_MS, positionMs)
            put(AudioDatabase.COLUMN_LAST_PLAYED_AT_MS, System.currentTimeMillis())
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

    private fun expirationCutoff(nowMs: Long, expirationDays: Long): Long {
        if (expirationDays <= 0L || expirationDays > nowMs / MILLIS_PER_DAY) return 0L
        return nowMs - expirationDays * MILLIS_PER_DAY
    }

    fun clearExpired(nowMs: Long, expirationDays: Long): Int {
        val cutoff = expirationCutoff(nowMs, expirationDays)
        if (cutoff == 0L) return 0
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
            arrayOf(cutoff.toString()),
        )
    }
}
