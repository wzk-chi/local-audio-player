package com.localaudio.player.app

import com.localaudio.player.data.model.AudioItem

/** A directory rename changes the path first. The next SAF scan can also change document URIs. */
internal fun queueReplacements(
    library: List<AudioItem>,
    queue: List<AudioItem>,
): Map<String, AudioItem> {
    if (queue.isEmpty() || library.isEmpty()) return emptyMap()
    val byKey = library.associateBy { it.key }
    val byHash by lazy(LazyThreadSafetyMode.NONE) { library.groupBy { it.contentHash } }
    return buildMap {
        for (queued in queue) {
            val current = byKey[queued.key] ?: queued.contentHash?.let { hash ->
                byHash[hash]?.singleOrNull {
                    it.folderUri == queued.folderUri && it.relativePath == queued.relativePath &&
                        it.title == queued.title
                }
            } ?: continue
            if (current != queued && (current.contentHash != null || queued.contentHash == null)) {
                put(queued.key, current)
            }
        }
    }
}
