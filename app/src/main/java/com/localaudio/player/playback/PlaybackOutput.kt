package com.localaudio.player.playback

import android.os.SystemClock
import com.localaudio.player.data.loudness.LOUDNESS_SMOOTH_DURATION_MS
import com.localaudio.player.data.loudness.LoudnessRepository
import com.localaudio.player.data.loudness.gainDb
import com.localaudio.player.data.model.AudioItem
import com.localaudio.player.data.settings.EqualizerSettings
import com.localaudio.player.data.settings.SettingsRepository
import kotlin.math.abs
import kotlin.math.log10

/** Combines fade-in, normalization and equalizer settings into one output update per tick. */
internal class PlaybackOutput(
    private val settingsRepository: SettingsRepository,
    private val loudnessRepository: LoudnessRepository,
) {
    private var volume = 1f
    private var fadeStartedAt: Long? = null
    private var gainDb = 0f
    private var targetGainDb = 0f
    private var startGainDb = 0f
    private var gainStartedAt: Long? = null
    private var appliedVolume = -1f
    private var appliedGainDb = Float.NaN
    private var appliedEqualizer: EqualizerSettings? = null

    val transitioning: Boolean get() = fadeStartedAt != null || gainStartedAt != null

    fun reset(item: AudioItem?) {
        fadeStartedAt = null
        volume = if (settingsRepository.state.value.fadeEnabled) 0f else 1f
        targetGainDb = targetGain(item)
        gainDb = targetGainDb
        gainStartedAt = null
        appliedEqualizer = null
    }

    fun startFade(player: PlatformPlayer, startImmediately: Boolean) {
        val settings = settingsRepository.state.value
        if (settings.fadeEnabled) {
            volume = 0f
            fadeStartedAt = if (startImmediately) SystemClock.uptimeMillis() else null
            player.prepareFadeIn(settings.fadeDurationMs, startImmediately)
        } else {
            finishFade(player)
        }
        apply(player)
    }

    fun update(player: PlatformPlayer?, item: AudioItem?) {
        val now = SystemClock.uptimeMillis()
        updateGain(targetGain(item), player?.isPlaying() == true, now)
        if (player == null || !player.isPrepared) return
        val settings = settingsRepository.state.value
        if (!settings.fadeEnabled) {
            finishFade(player)
        } else {
            fadeStartedAt?.let { start ->
                volume = ((now - start).toFloat() / settings.fadeDurationMs).coerceIn(0f, 1f)
                if (volume >= 1f) fadeStartedAt = null
            }
        }
        apply(player)
    }

    private fun finishFade(player: PlatformPlayer) {
        player.finishFadeIn()
        volume = 1f
        fadeStartedAt = null
    }

    private fun targetGain(item: AudioItem?): Float {
        if (!settingsRepository.state.value.loudnessEnabled) return 0f
        return item?.contentHash?.let(loudnessRepository::resultFor)?.gainDb() ?: 0f
    }

    private fun updateGain(target: Float, animate: Boolean, now: Long) {
        if (!animate) {
            gainDb = target
            targetGainDb = target
            gainStartedAt = null
            return
        }
        if (abs(target - targetGainDb) > GAIN_EPSILON) {
            startGainDb = gainDb
            targetGainDb = target
            gainStartedAt = now
        }
        val start = gainStartedAt ?: return
        val progress = ((now - start).toFloat() / LOUDNESS_SMOOTH_DURATION_MS).coerceIn(0f, 1f)
        gainDb = startGainDb + (targetGainDb - startGainDb) * progress
        if (progress >= 1f) {
            gainDb = targetGainDb
            gainStartedAt = null
        }
    }

    private fun apply(player: PlatformPlayer) {
        val equalizer = settingsRepository.state.value.equalizer
        // The platform VolumeShaper owns the fade curve when available.
        val baseVolume = if (player.isFadeInControlled) 1f else volume
        if (appliedVolume == baseVolume && appliedGainDb == gainDb && appliedEqualizer == equalizer) return
        player.setGainAndVolume(gainDb, baseVolume, equalizer)
        appliedVolume = baseVolume
        appliedGainDb = gainDb
        appliedEqualizer = equalizer
    }

    fun debugState(item: AudioItem?): LoudnessDebugState? {
        val hash = item?.contentHash?.takeIf { it.isNotBlank() } ?: return null
        val settings = settingsRepository.state.value
        val result = loudnessRepository.resultFor(hash)
        val peakDb = result?.peak
            ?.takeIf { it > 0f && it.isFinite() }
            ?.let { 20f * log10(it) }
        return LoudnessDebugState(
            enabled = settings.loudnessEnabled,
            analysisPending = loudnessRepository.isAnalysisPending(hash),
            measuredLufs = result?.integratedLufs,
            peakDb = peakDb,
            targetGainDb = if (settings.loudnessEnabled) result?.gainDb() ?: 0f else 0f,
            appliedGainDb = gainDb,
            analysisVersion = result?.analysisVersion,
        )
    }

    private companion object {
        const val GAIN_EPSILON = 0.001f
    }
}
