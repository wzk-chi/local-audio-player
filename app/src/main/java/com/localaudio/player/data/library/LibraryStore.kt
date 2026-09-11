package com.localaudio.player.data.library

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import com.localaudio.player.data.database.AudioDatabase
import com.localaudio.player.data.hash.CONTENT_HASH_ALGORITHM
import com.localaudio.player.data.model.AudioItem
import com.localaudio.player.data.model.FolderItem
import org.json.JSONArray
import org.json.JSONObject

class LibraryStore(context: Context, private val database: AudioDatabase) {
    private val preferences = context.getSharedPreferences("local_audio", Context.MODE_PRIVATE)

    fun readFolders(): List<FolderItem> = runCatching {
        val json = JSONArray(preferences.getString(KEY_FOLDERS, "[]"))
        (0 until json.length()).map { index ->
            val value = json.get(index)
            if (value is JSONObject) {
                val uri = value.getString("uri")
                FolderItem(uri, value.optString("name").ifBlank { fallbackFolderName(Uri.parse(uri)) })
            } else {
                val uri = value.toString()
                FolderItem(uri, fallbackFolderName(Uri.parse(uri)))
            }
        }
    }.getOrDefault(emptyList())

    fun writeFolders(folders: List<FolderItem>) {
        val json = JSONArray()
        folders.forEach { folder ->
            json.put(
                JSONObject()
                    .put("uri", folder.uri)
                    .put("name", folder.displayName),
            )
        }
        // Folder roots must be durable before a scan can outlive the process.
        // This method is always called from the repository's background writer.
        check(preferences.edit().putString(KEY_FOLDERS, json.toString()).commit()) {
            "无法保存音乐库文件夹"
        }
    }

    fun readItems(): List<AudioItem> = runCatching {
        database.readableDatabase.query(
            AudioDatabase.TABLE_AUDIO_ITEMS,
            AUDIO_ITEM_COLUMNS,
            null,
            null,
            null,
            null,
            "rowid ASC",
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.toAudioItem())
            }
        }.distinctBy { it.key }
    }.getOrDefault(emptyList())

    fun writeItems(items: List<AudioItem>) {
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            val memories = readPlaybackMemories(db)
            db.delete(AudioDatabase.TABLE_AUDIO_ITEMS, null, null)
            items.distinctBy { it.key }.forEach { item ->
                db.insertOrThrow(
                    AudioDatabase.TABLE_AUDIO_ITEMS,
                    null,
                    item.toContentValues(memories.forItem(item)),
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun updateItem(item: AudioItem) {
        database.writableDatabase.update(
            AudioDatabase.TABLE_AUDIO_ITEMS,
            item.toContentValues(),
            "${AudioDatabase.COLUMN_URI} = ?",
            arrayOf(item.uri.toString()),
        )
    }

    /** Replaces only one scanned root while keeping other library roots untouched. */
    fun replaceItemsForFolder(folderUri: String, items: List<AudioItem>) {
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            val memories = readPlaybackMemories(
                db = db,
                selection = "${AudioDatabase.COLUMN_FOLDER_URI} = ?",
                selectionArgs = arrayOf(folderUri),
            )
            db.delete(
                AudioDatabase.TABLE_AUDIO_ITEMS,
                "${AudioDatabase.COLUMN_FOLDER_URI} = ?",
                arrayOf(folderUri),
            )
            items
                .asSequence()
                .filter { it.folderUri == folderUri }
                .distinctBy { it.key }
                .forEach { item ->
                    db.insertOrThrow(
                        AudioDatabase.TABLE_AUDIO_ITEMS,
                        null,
                        item.toContentValues(memories.forItem(item)),
                    )
                }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun Cursor.toAudioItem(): AudioItem {
        val hash = getString(getColumnIndexOrThrow(AudioDatabase.COLUMN_CONTENT_HASH))
        val hashAlgorithm = getString(getColumnIndexOrThrow(AudioDatabase.COLUMN_CONTENT_HASH_ALGORITHM))
        return AudioItem(
            uri = Uri.parse(getString(getColumnIndexOrThrow(AudioDatabase.COLUMN_URI))),
            title = getString(getColumnIndexOrThrow(AudioDatabase.COLUMN_TITLE)),
            artist = getString(getColumnIndexOrThrow(AudioDatabase.COLUMN_ARTIST)),
            durationMs = getLong(getColumnIndexOrThrow(AudioDatabase.COLUMN_DURATION_MS)),
            folderUri = getString(getColumnIndexOrThrow(AudioDatabase.COLUMN_FOLDER_URI)),
            folderName = getString(getColumnIndexOrThrow(AudioDatabase.COLUMN_FOLDER_NAME)),
            relativePath = getString(getColumnIndexOrThrow(AudioDatabase.COLUMN_RELATIVE_PATH)),
            sizeBytes = getLong(getColumnIndexOrThrow(AudioDatabase.COLUMN_SIZE_BYTES)),
            lastModifiedMs = getLong(getColumnIndexOrThrow(AudioDatabase.COLUMN_LAST_MODIFIED_MS)),
            contentHash = hash.takeIf {
                !it.isNullOrBlank() && hashAlgorithm == CONTENT_HASH_ALGORITHM
            },
        )
    }

    private fun AudioItem.toContentValues(memory: StoredPlaybackMemory? = null): ContentValues = ContentValues().apply {
        put(AudioDatabase.COLUMN_URI, uri.toString())
        put(AudioDatabase.COLUMN_TITLE, title)
        put(AudioDatabase.COLUMN_ARTIST, artist)
        put(AudioDatabase.COLUMN_DURATION_MS, durationMs)
        put(AudioDatabase.COLUMN_FOLDER_URI, folderUri)
        put(AudioDatabase.COLUMN_FOLDER_NAME, folderName)
        put(AudioDatabase.COLUMN_RELATIVE_PATH, relativePath)
        put(AudioDatabase.COLUMN_SIZE_BYTES, sizeBytes)
        put(AudioDatabase.COLUMN_LAST_MODIFIED_MS, lastModifiedMs)
        memory?.let {
            put(AudioDatabase.COLUMN_MEMORY_POSITION_MS, it.positionMs)
            put(AudioDatabase.COLUMN_LAST_PLAYED_AT_MS, it.lastPlayedAtMs)
        }
        if (contentHash.isNullOrBlank()) {
            putNull(AudioDatabase.COLUMN_CONTENT_HASH_ALGORITHM)
            putNull(AudioDatabase.COLUMN_CONTENT_HASH)
        } else {
            put(AudioDatabase.COLUMN_CONTENT_HASH_ALGORITHM, CONTENT_HASH_ALGORITHM)
            put(AudioDatabase.COLUMN_CONTENT_HASH, contentHash)
        }
    }

    private fun readPlaybackMemories(
        db: android.database.sqlite.SQLiteDatabase,
        selection: String? = null,
        selectionArgs: Array<String>? = null,
    ): StoredPlaybackMemories {
        val byUri = HashMap<String, StoredPlaybackMemory>()
        val byHash = HashMap<String, StoredPlaybackMemory>()
        val duplicateHashes = HashSet<String>()
        db.query(
            AudioDatabase.TABLE_AUDIO_ITEMS,
            arrayOf(
                AudioDatabase.COLUMN_URI,
                AudioDatabase.COLUMN_CONTENT_HASH_ALGORITHM,
                AudioDatabase.COLUMN_CONTENT_HASH,
                AudioDatabase.COLUMN_MEMORY_POSITION_MS,
                AudioDatabase.COLUMN_LAST_PLAYED_AT_MS,
            ),
            selection,
            selectionArgs,
            null,
            null,
            null,
        ).use { cursor ->
            val uriIndex = cursor.getColumnIndexOrThrow(AudioDatabase.COLUMN_URI)
            val hashAlgorithmIndex = cursor.getColumnIndexOrThrow(
                AudioDatabase.COLUMN_CONTENT_HASH_ALGORITHM,
            )
            val hashIndex = cursor.getColumnIndexOrThrow(AudioDatabase.COLUMN_CONTENT_HASH)
            val positionIndex = cursor.getColumnIndexOrThrow(AudioDatabase.COLUMN_MEMORY_POSITION_MS)
            val playedAtIndex = cursor.getColumnIndexOrThrow(AudioDatabase.COLUMN_LAST_PLAYED_AT_MS)
            while (cursor.moveToNext()) {
                if (cursor.isNull(positionIndex) || cursor.isNull(playedAtIndex)) continue
                val memory = StoredPlaybackMemory(
                    positionMs = cursor.getLong(positionIndex).coerceAtLeast(0L),
                    lastPlayedAtMs = cursor.getLong(playedAtIndex),
                    contentHash = cursor.getString(hashIndex).takeIf {
                        !it.isNullOrBlank() &&
                            cursor.getString(hashAlgorithmIndex) == CONTENT_HASH_ALGORITHM
                    },
                )
                byUri[cursor.getString(uriIndex)] = memory
                memory.contentHash?.let { hash ->
                    if (duplicateHashes.add(hash)) {
                        byHash[hash] = memory
                    } else {
                        byHash.remove(hash)
                    }
                }
            }
        }
        return StoredPlaybackMemories(byUri = byUri, uniqueByHash = byHash)
    }

    private data class StoredPlaybackMemory(
        val positionMs: Long,
        val lastPlayedAtMs: Long,
        val contentHash: String?,
    )

    private data class StoredPlaybackMemories(
        val byUri: Map<String, StoredPlaybackMemory>,
        val uniqueByHash: Map<String, StoredPlaybackMemory>,
    ) {
        fun forItem(item: AudioItem): StoredPlaybackMemory? {
            val direct = byUri[item.uri.toString()]
            if (direct != null) return direct.takeIf { it.matches(item) }
            return item.contentHash
                ?.let(uniqueByHash::get)
                ?.takeIf { it.matches(item) }
        }

        private fun StoredPlaybackMemory.matches(item: AudioItem): Boolean =
            contentHash == null || item.contentHash == null || contentHash == item.contentHash
    }

    private companion object {
        val AUDIO_ITEM_COLUMNS = arrayOf(
            AudioDatabase.COLUMN_URI,
            AudioDatabase.COLUMN_TITLE,
            AudioDatabase.COLUMN_ARTIST,
            AudioDatabase.COLUMN_DURATION_MS,
            AudioDatabase.COLUMN_FOLDER_URI,
            AudioDatabase.COLUMN_FOLDER_NAME,
            AudioDatabase.COLUMN_RELATIVE_PATH,
            AudioDatabase.COLUMN_SIZE_BYTES,
            AudioDatabase.COLUMN_LAST_MODIFIED_MS,
            AudioDatabase.COLUMN_CONTENT_HASH_ALGORITHM,
            AudioDatabase.COLUMN_CONTENT_HASH,
        )
        const val KEY_FOLDERS = "folders_json"
    }
}
