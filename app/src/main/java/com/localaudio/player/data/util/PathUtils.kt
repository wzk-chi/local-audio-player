package com.localaudio.player.data.util

/** Returns whether [path] is [parent] or one of its descendants. */
internal fun isInPath(path: String, parent: String): Boolean =
    parent.isEmpty() || path == parent || path.startsWith("$parent/")

/** Replaces a path prefix while preserving the descendant suffix. */
internal fun replacePath(path: String, oldPath: String, newPath: String): String =
    if (path == oldPath) newPath else newPath + path.removePrefix(oldPath)
