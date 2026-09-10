package com.localaudio.player.data.settings

import android.content.Context
import android.content.SharedPreferences
import com.localaudio.player.data.model.FolderLocation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/** Owns typed settings state and its SharedPreferences persistence. */
class SettingsRepository(context: Context) {
    private val preferences = context.getSharedPreferences("local_audio", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(readFromPreferences())

    val state: StateFlow<AppSettings> = _state.asStateFlow()

    fun updateThemeMode(value: ThemeMode) =
        updateString(KEY_THEME, value.name) { it.copy(themeMode = value) }

    fun updateHomeHeaderMode(value: HomeHeaderMode) =
        updateString(KEY_HEADER, value.name) { it.copy(homeHeaderMode = value) }

    fun updateHomeListBottomAligned(value: Boolean) =
        updateBoolean(KEY_HOME_LIST_BOTTOM_UP, value) { it.copy(homeListBottomAligned = value) }

    fun updateShowAlbumCover(value: Boolean) =
        updateBoolean(KEY_SHOW_ALBUM_COVER, value) { it.copy(showAlbumCover = value) }

    fun updateShowWhenLocked(value: Boolean) =
        updateBoolean(KEY_SHOW_WHEN_LOCKED, value) { it.copy(showWhenLocked = value) }

    fun updateTimerEnabled(value: Boolean) =
        updateBoolean(KEY_TIMER_ENABLED, value) { it.copy(timerEnabled = value) }

    fun updateTimerDurationMs(value: Long) =
        updateLong(KEY_TIMER_DURATION, value) { it.copy(timerDurationMs = value) }

    fun updateWaitForCurrentEnd(value: Boolean) =
        updateBoolean(KEY_WAIT_FOR_END, value) { it.copy(waitForCurrentEnd = value) }

    fun updateSeekStepMs(value: Long) {
        val normalized = value.coerceAtLeast(1_000L)
        updateLong(KEY_SEEK_STEP, normalized) { it.copy(seekStepMs = normalized) }
    }

    fun updateRepeatMode(value: Int) {
        val normalized = value.coerceIn(REPEAT_OFF, REPEAT_ALL)
        updateInt(KEY_REPEAT, normalized) { it.copy(repeatMode = normalized) }
    }

    fun updateShuffleEnabled(value: Boolean) =
        updateBoolean(KEY_SHUFFLE, value) { it.copy(shuffleEnabled = value) }

    fun updateFadeEnabled(value: Boolean) =
        updateBoolean(KEY_FADE_ENABLED, value) { it.copy(fadeEnabled = value) }

    fun updateFadeDurationMs(value: Long) {
        val normalized = (value / FADE_DURATION_STEP_MS)
            .coerceIn(MIN_FADE_DURATION_MS / FADE_DURATION_STEP_MS, MAX_FADE_DURATION_MS / FADE_DURATION_STEP_MS)
            .times(FADE_DURATION_STEP_MS)
        updateLong(KEY_FADE_DURATION, normalized) { it.copy(fadeDurationMs = normalized) }
    }

    fun updateLoudnessEnabled(value: Boolean) =
        updateBoolean(KEY_LOUDNESS_ENABLED, value) { it.copy(loudnessEnabled = value) }

    fun updateMemoryPlaybackEnabled(value: Boolean) =
        updateBoolean(KEY_MEMORY_PLAYBACK_ENABLED, value) { it.copy(memoryPlaybackEnabled = value) }

    fun updateMemoryExpirationDays(value: Long) {
        if (!_state.value.memoryPlaybackEnabled) return
        val normalized = normalizeMemoryExpirationDays(value)
        updateLong(KEY_MEMORY_EXPIRATION_DAYS, normalized) {
            it.copy(memoryExpirationDays = normalized)
        }
    }

    fun updateEqualizerEnabled(value: Boolean) = updateState(
        preferences.edit().putBoolean(KEY_EQUALIZER_ENABLED, value),
    ) {
        it.copy(equalizer = it.equalizer.copy(enabled = value))
    }

    fun updateEqualizerPreset(value: EqualizerPreset) {
        val current = _state.value.equalizer
        val customGains = normalizeEqualizerGains(current.customGainsDb)
        val gains = if (value == EqualizerPreset.CUSTOM) {
            customGains
        } else {
            normalizeEqualizerGains(value.defaultGainsDb())
        }
        updateState(
            preferences.edit()
                .putString(KEY_EQUALIZER_PRESET, value.name)
                .putString(KEY_EQUALIZER_GAINS, gains.joinToString(","))
                .putString(KEY_EQUALIZER_CUSTOM_GAINS, customGains.joinToString(",")),
        ) {
            it.copy(
                equalizer = it.equalizer.copy(
                    preset = value,
                    gainsDb = gains,
                    customGainsDb = customGains,
                ),
            )
        }
    }

    fun updateEqualizerBandGain(index: Int, value: Int) {
        if (index !in 0 until EQUALIZER_BAND_COUNT) return
        val current = _state.value.equalizer
        val gains = current.gainsDb.toMutableList().apply {
            while (size < EQUALIZER_BAND_COUNT) add(0)
            this[index] = value.coerceIn(EQUALIZER_MIN_GAIN_DB, EQUALIZER_MAX_GAIN_DB)
        }.let(::normalizeEqualizerGains)
        updateState(
            preferences.edit()
                .putString(KEY_EQUALIZER_PRESET, EqualizerPreset.CUSTOM.name)
                .putString(KEY_EQUALIZER_GAINS, gains.joinToString(","))
                .putString(KEY_EQUALIZER_CUSTOM_GAINS, gains.joinToString(",")),
        ) {
            it.copy(
                equalizer = it.equalizer.copy(
                    preset = EqualizerPreset.CUSTOM,
                    gainsDb = gains,
                    customGainsDb = gains,
                ),
            )
        }
    }

    fun updateTimerDurationOptions(values: List<Long>) {
        val options = values.filter { it > 0L }.distinct().sorted()
        if (options.isEmpty()) return
        val selected = _state.value.timerDurationMs
        val normalizedSelected = if (selected in options) selected else options.first()
        updateState(
            preferences.edit()
                .putString(KEY_TIMER_OPTIONS, options.joinToString(","))
                .putLong(KEY_TIMER_DURATION, normalizedSelected),
        ) {
            it.copy(
                timerDurationOptionsMs = options,
                timerDurationMs = normalizedSelected,
            )
        }
    }

    fun updateSavedHomeLocation(value: FolderLocation?) {
        val editor = preferences.edit()
        if (value == null) {
            editor.remove(KEY_HOME_LOCATION)
        } else {
            editor.putString(
                KEY_HOME_LOCATION,
                JSONObject()
                    .put("folderUri", value.folderUri)
                    .put("rootName", value.rootName)
                    .put("relativePath", value.relativePath)
                    .put("name", value.name)
                    .toString(),
            )
        }
        updateState(editor) { it.copy(savedHomeLocation = value) }
    }

    @Synchronized
    private fun updateState(
        editor: SharedPreferences.Editor,
        transform: (AppSettings) -> AppSettings,
    ) {
        val current = _state.value
        val next = transform(current)
        if (next == current) return
        editor.apply()
        _state.value = next
    }

    private fun updateString(
        key: String,
        value: String,
        transform: (AppSettings) -> AppSettings,
    ) = updateState(preferences.edit().putString(key, value), transform)

    private fun updateBoolean(
        key: String,
        value: Boolean,
        transform: (AppSettings) -> AppSettings,
    ) = updateState(preferences.edit().putBoolean(key, value), transform)

    private fun updateLong(
        key: String,
        value: Long,
        transform: (AppSettings) -> AppSettings,
    ) = updateState(preferences.edit().putLong(key, value), transform)

    private fun updateInt(
        key: String,
        value: Int,
        transform: (AppSettings) -> AppSettings,
    ) = updateState(preferences.edit().putInt(key, value), transform)

    fun notificationRequested(): Boolean = preferences.getBoolean(KEY_NOTIFICATION_REQUESTED, false)

    fun markNotificationRequested() {
        preferences.edit().putBoolean(KEY_NOTIFICATION_REQUESTED, true).apply()
    }

    private fun readFromPreferences(): AppSettings {
        val options = preferences.getString(KEY_TIMER_OPTIONS, null)
            ?.split(',')
            ?.mapNotNull { it.toLongOrNull() }
            ?.filter { it > 0L }
            ?.distinct()
            ?.sorted()
            ?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_TIMER_DURATIONS_MS
        val duration = preferences.getLong(KEY_TIMER_DURATION, options.first())
            .takeIf { it in options } ?: options.first()
        return AppSettings(
            themeMode = enumOrDefault(preferences.getString(KEY_THEME, null), ThemeMode.SYSTEM),
            homeHeaderMode = enumOrDefault(
                preferences.getString(KEY_HEADER, null),
                HomeHeaderMode.FIXED,
            ),
            homeListBottomAligned = preferences.getBoolean(KEY_HOME_LIST_BOTTOM_UP, false),
            showAlbumCover = preferences.getBoolean(KEY_SHOW_ALBUM_COVER, true),
            showWhenLocked = preferences.getBoolean(KEY_SHOW_WHEN_LOCKED, false),
            timerEnabled = preferences.getBoolean(KEY_TIMER_ENABLED, true),
            timerDurationMs = duration,
            timerDurationOptionsMs = options,
            waitForCurrentEnd = preferences.getBoolean(KEY_WAIT_FOR_END, true),
            seekStepMs = preferences.getLong(KEY_SEEK_STEP, 10_000L).coerceAtLeast(1_000L),
            repeatMode = preferences.getInt(KEY_REPEAT, REPEAT_ALL).coerceIn(REPEAT_OFF, REPEAT_ALL),
            shuffleEnabled = preferences.getBoolean(KEY_SHUFFLE, false),
            fadeEnabled = preferences.getBoolean(KEY_FADE_ENABLED, true),
            fadeDurationMs = preferences.getLong(KEY_FADE_DURATION, 1_000L)
                .coerceIn(MIN_FADE_DURATION_MS, MAX_FADE_DURATION_MS)
                .let { (it / FADE_DURATION_STEP_MS) * FADE_DURATION_STEP_MS },
            loudnessEnabled = preferences.getBoolean(KEY_LOUDNESS_ENABLED, true),
            memoryPlaybackEnabled = preferences.getBoolean(KEY_MEMORY_PLAYBACK_ENABLED, false),
            memoryExpirationDays = normalizeMemoryExpirationDays(
                preferences.getLong(
                    KEY_MEMORY_EXPIRATION_DAYS,
                    DEFAULT_MEMORY_EXPIRATION_DAYS,
                ),
            ),
            equalizer = decodeEqualizer(),
            savedHomeLocation = decodeLocation(preferences.getString(KEY_HOME_LOCATION, null)),
        )
    }

    private fun decodeEqualizer(): EqualizerSettings {
        val preset = preferences.getString(KEY_EQUALIZER_PRESET, null)
            ?.let { value -> runCatching { EqualizerPreset.valueOf(value) }.getOrNull() }
            ?: EqualizerPreset.FLAT
        val storedGains = preferences.getString(KEY_EQUALIZER_GAINS, null)
            ?.split(',')
            ?.mapNotNull(String::toIntOrNull)
        val customGains = preferences.getString(KEY_EQUALIZER_CUSTOM_GAINS, null)
            ?.split(',')
            ?.mapNotNull(String::toIntOrNull)
            ?: if (preset == EqualizerPreset.CUSTOM) {
                storedGains ?: EQUALIZER_FLAT_GAINS_DB
            } else {
                EQUALIZER_FLAT_GAINS_DB
            }
        val gains = storedGains ?: preset.defaultGainsDb()
        return EqualizerSettings(
            enabled = preferences.getBoolean(KEY_EQUALIZER_ENABLED, false),
            preset = preset,
            gainsDb = normalizeEqualizerGains(gains),
            customGainsDb = normalizeEqualizerGains(customGains),
        )
    }

    private inline fun <reified T : Enum<T>> enumOrDefault(value: String?, default: T): T =
        value?.let { runCatching { enumValueOf<T>(it) }.getOrNull() } ?: default

    private fun decodeLocation(value: String?): FolderLocation? = runCatching {
        if (value.isNullOrBlank()) return@runCatching null
        val json = JSONObject(value)
        FolderLocation(
            folderUri = json.getString("folderUri"),
            rootName = json.getString("rootName"),
            relativePath = json.getString("relativePath"),
            name = json.getString("name"),
        )
    }.getOrNull()

    private companion object {
        const val KEY_THEME = "theme"
        const val KEY_HEADER = "header"
        const val KEY_HOME_LIST_BOTTOM_UP = "home_list_bottom_up"
        const val KEY_SHOW_ALBUM_COVER = "show_album_cover"
        const val KEY_SHOW_WHEN_LOCKED = "show_when_locked"
        const val KEY_TIMER_ENABLED = "timer_enabled"
        const val KEY_TIMER_DURATION = "timer_duration"
        const val KEY_TIMER_OPTIONS = "timer_options"
        const val KEY_WAIT_FOR_END = "wait_for_end"
        const val KEY_SEEK_STEP = "seek_step"
        const val KEY_REPEAT = "repeat"
        const val KEY_SHUFFLE = "shuffle"
        const val KEY_FADE_ENABLED = "fade_enabled"
        const val KEY_FADE_DURATION = "fade_duration"
        const val KEY_LOUDNESS_ENABLED = "loudness_enabled"
        const val KEY_MEMORY_PLAYBACK_ENABLED = "memory_playback_enabled"
        const val KEY_MEMORY_EXPIRATION_DAYS = "memory_expiration_days"
        const val KEY_EQUALIZER_ENABLED = "equalizer_enabled"
        const val KEY_EQUALIZER_PRESET = "equalizer_preset"
        const val KEY_EQUALIZER_GAINS = "equalizer_gains"
        const val KEY_EQUALIZER_CUSTOM_GAINS = "equalizer_custom_gains"
        const val KEY_HOME_LOCATION = "home_location"
        const val KEY_NOTIFICATION_REQUESTED = "notification_requested"

        private fun normalizeMemoryExpirationDays(value: Long): Long =
            if (value == INFINITE_MEMORY_EXPIRATION_DAYS) {
                INFINITE_MEMORY_EXPIRATION_DAYS
            } else {
                value.coerceAtLeast(MIN_MEMORY_EXPIRATION_DAYS)
            }
    }
}
