package com.localaudio.player.ui.util

/** Formats a library-relative path for display. */
internal fun displayPath(folderName: String, relativePath: String): String =
    if (relativePath.isBlank()) folderName else "$folderName/$relativePath"
