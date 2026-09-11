package com.localaudio.player.data.settings

import com.localaudio.player.data.model.FolderLocation

enum class ThemeMode { SYSTEM, LIGHT, DARK }

enum class HomeHeaderMode { FIXED, HIDDEN, AUTO }

const val REPEAT_OFF = 0
const val REPEAT_ONE = 1
const val REPEAT_ALL = 2

const val MIN_FADE_DURATION_MS = 100L
const val MAX_FADE_DURATION_MS = 3_000L
const val FADE_DURATION_STEP_MS = 100L

const val DEFAULT_MEMORY_EXPIRATION_DAYS = 2L
const val MIN_MEMORY_EXPIRATION_DAYS = 1L
const val INFINITE_MEMORY_EXPIRATION_DAYS = 0L
const val MEMORY_POSITION_THRESHOLD_MS = 5_000L
const val MEMORY_RESUME_OVERLAP_MS = 3_000L
const val MILLIS_PER_DAY = 24L * 60L * 60L * 1_000L

val DEFAULT_TIMER_DURATIONS_MS = listOf(
    30 * 60_000L,
    45 * 60_000L,
    60 * 60_000L,
    2 * 60 * 60_000L,
)

data class AppSettings(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val homeHeaderMode: HomeHeaderMode = HomeHeaderMode.FIXED,
    val homeListBottomAligned: Boolean = false,
    val showAlbumCover: Boolean = true,
    val showWhenLocked: Boolean = false,
    val timerEnabled: Boolean = true,
    val timerDurationMs: Long = 30 * 60_000L,
    val timerDurationOptionsMs: List<Long> = DEFAULT_TIMER_DURATIONS_MS,
    val waitForCurrentEnd: Boolean = true,
    val seekStepMs: Long = 10_000L,
    val repeatMode: Int = REPEAT_ALL,
    val shuffleEnabled: Boolean = false,
    val fadeEnabled: Boolean = true,
    val fadeDurationMs: Long = 1_000L,
    val loudnessEnabled: Boolean = true,
    val memoryPlaybackEnabled: Boolean = false,
    val memoryExpirationDays: Long = DEFAULT_MEMORY_EXPIRATION_DAYS,
    val equalizer: EqualizerSettings = EqualizerSettings(),
    val savedHomeLocation: FolderLocation? = null,
)
