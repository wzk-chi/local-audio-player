package com.localaudio.player.playback

import com.localaudio.player.data.model.AudioItem
import com.localaudio.player.data.skip.AutoSkipRepository
import com.localaudio.player.data.skip.DirectorySkipRepository

internal data class AutoSkipPreview(
    val audioKey: String,
    val startMs: Long,
    val endMs: Long,
) {
    val playFromMs: Long get() = (startMs - PADDING_MS).coerceAtLeast(0L)

    fun stopAt(durationMs: Long): Long {
        val paddedEnd = endMs.coerceAtMost(Long.MAX_VALUE - PADDING_MS) + PADDING_MS
        return if (durationMs > 0L) paddedEnd.coerceAtMost(durationMs) else paddedEnd
    }

    private companion object {
        const val PADDING_MS = 3_000L
    }
}

/** Resolves track and directory rules without changing playback or seeking the player. */
internal class AutoSkipPolicy(
    private val autoSkipRepository: AutoSkipRepository,
    private val directorySkipRepository: DirectorySkipRepository,
) {
    private var cachedSkipRanges: List<SkipRange> = emptyList()
    private var cachedSkipContentHash: String? = null
    private var cachedSkipFolderUri: String? = null
    private var cachedSkipRelativePath: String? = null
    private var cachedSkipDurationMs = Long.MIN_VALUE
    private var cachedAutoSkipRevision = Long.MIN_VALUE
    private var cachedDirectorySkipRevision = Long.MIN_VALUE
    private var cachedSkipPreview: AutoSkipPreview? = null

    fun targetAt(item: AudioItem, position: Long, duration: Long, preview: AutoSkipPreview?): Long? {
        val ranges = rangesFor(item, duration, preview)
        var low = 0
        var high = ranges.lastIndex
        while (low <= high) {
            val middle = (low + high) ushr 1
            val range = ranges[middle]
            when {
                position < range.startMs -> high = middle - 1
                position >= range.endMs -> low = middle + 1
                else -> return range.endMs.coerceAtMost(duration).takeIf { it > position }
            }
        }
        return null
    }

    /**
     * Builds the effective ranges only when the current track, duration, preview, or rules change.
     * The returned ranges are sorted and merged, which makes the tick a binary search with no
     * per-tick collection or interval allocations.
     */
    private fun rangesFor(
        item: AudioItem,
        durationMs: Long,
        preview: AutoSkipPreview?,
    ): List<SkipRange> {
        val autoSkipRevision = autoSkipRepository.revision
        val directorySkipRevision = directorySkipRepository.revision
        if (cachedSkipContentHash == item.contentHash &&
            cachedSkipFolderUri == item.folderUri &&
            cachedSkipRelativePath == item.relativePath &&
            cachedSkipDurationMs == durationMs &&
            cachedAutoSkipRevision == autoSkipRevision &&
            cachedDirectorySkipRevision == directorySkipRevision &&
            cachedSkipPreview == preview
        ) {
            return cachedSkipRanges
        }

        val candidates = ArrayList<SkipRange>()
        if (preview != null) {
            candidates += SkipRange(preview.startMs, preview.endMs)
        } else {
            item.contentHash
                ?.let { autoSkipRepository.segmentsFor(it) }
                ?.forEach { segment ->
                    candidates += SkipRange(segment.startMs, segment.endMs)
                }
            candidates += directorySkipSegments(item, durationMs)
        }
        candidates.sortBy { it.startMs }

        val merged = ArrayList<SkipRange>(candidates.size)
        candidates.forEach { range ->
            if (range.endMs <= range.startMs) return@forEach
            val lastIndex = merged.lastIndex
            if (lastIndex >= 0 && range.startMs <= merged[lastIndex].endMs) {
                val last = merged[lastIndex]
                if (range.endMs > last.endMs) {
                    merged[lastIndex] = last.copy(endMs = range.endMs)
                }
            } else {
                merged += range
            }
        }

        cachedSkipContentHash = item.contentHash
        cachedSkipFolderUri = item.folderUri
        cachedSkipRelativePath = item.relativePath
        cachedSkipDurationMs = durationMs
        cachedAutoSkipRevision = autoSkipRevision
        cachedDirectorySkipRevision = directorySkipRevision
        cachedSkipPreview = preview
        cachedSkipRanges = if (merged.isEmpty()) emptyList() else merged
        return cachedSkipRanges
    }

    private fun directorySkipSegments(item: AudioItem, durationMs: Long): List<SkipRange> {
        val rule = directorySkipRepository.ruleFor(item.folderUri, item.relativePath) ?: return emptyList()
        val ranges = ArrayList<SkipRange>(2)
        val startMs = rule.startSeconds.coerceAtMost(Long.MAX_VALUE / 1_000L) * 1_000L
        if (startMs > 0L) {
            ranges += SkipRange(0L, startMs.coerceAtMost(durationMs))
        }
        val endMs = rule.endSeconds.coerceAtMost(Long.MAX_VALUE / 1_000L) * 1_000L
        if (endMs > 0L && durationMs > 0L) {
            ranges += SkipRange((durationMs - endMs).coerceAtLeast(0L), durationMs)
        }
        return ranges.filter { it.endMs > it.startMs }
    }

    private data class SkipRange(
        val startMs: Long,
        val endMs: Long,
    )
}
