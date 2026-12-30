package com.localaudio.player.playback

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.localaudio.player.data.library.LibraryRepository
import com.localaudio.player.data.library.PlaybackMemoryRepository
import com.localaudio.player.data.loudness.LoudnessRepository
import com.localaudio.player.data.model.AudioItem
import com.localaudio.player.data.settings.SettingsRepository
import com.localaudio.player.data.skip.AutoSkipRepository
import com.localaudio.player.data.skip.DirectorySkipRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class PlaybackCoordinator(
    private val settingsRepository: SettingsRepository,
    autoSkipRepository: AutoSkipRepository,
    directorySkipRepository: DirectorySkipRepository,
    private val loudnessRepository: LoudnessRepository,
    private val playbackStore: PlaybackStore,
    private val playbackMemoryRepository: PlaybackMemoryRepository,
    private val libraryRepository: LibraryRepository,
    private val queueNavigator: QueueNavigator,
    private val sleepTimer: SleepTimer,
    private val mainHandler: Handler,
    private val onPlaybackStarted: () -> Unit,
) {
    private val _state = MutableStateFlow(PlaybackState())
    private var player: PlatformPlayer? = null
    private var queue = emptyList<AudioItem>()
    private var currentIndex = -1
    private var desiredPlaying = false
    private var savedPositionMs = 0L
    private var pendingSeekMs: Long? = null
    private var canRememberPosition = false
    private var contentValidationToken = 0L
    private var autoSkipMarkingAudioKey: String? = null
    private var currentGeneration: Long? = null
    private var terminalHandled = false
    private var consecutiveLoadFailures = 0
    private var timerState = SleepTimerState()
    private var tickScheduled = false
    private val output = PlaybackOutput(settingsRepository, loudnessRepository)
    private var autoSkipPreview: AutoSkipPreview? = null
    private val autoSkip = AutoSkipPolicy(autoSkipRepository, directorySkipRepository)
    private var lastPositionPersistedAtMs = SystemClock.elapsedRealtime()

    private val tick = object : Runnable {
        override fun run() {
            tickScheduled = false
            checkTimer()
            checkAutoSkipPreview()
            checkAutoSkip()
            output.update(player, queue.getOrNull(currentIndex))
            persistPositionIfNeeded()
            publishState()
            if (player?.isPlaying() == true || timerState.expireAt > 0L || output.transitioning) {
                scheduleTick()
            }
        }
    }

    val state: StateFlow<PlaybackState> = _state.asStateFlow()

    init {
        val snapshot = playbackStore.readSnapshot()
        queue = snapshot?.queue ?: emptyList()
        currentIndex = snapshot?.currentIndex ?: -1
        savedPositionMs = queue.getOrNull(currentIndex)?.let(::memoryPositionFor) ?: 0L
        output.reset(queue.getOrNull(currentIndex))
        publishState()
    }

    fun attachPlayer(player: PlatformPlayer) {
        this.player = player
        publishState()
    }

    /** Refreshes output gain after settings or a background loudness analysis changes. */
    fun refresh() {
        runOnMain {
            requestLoudnessAnalysis()
            output.update(player, queue.getOrNull(currentIndex))
            if (output.transitioning) scheduleTick()
            publishState()
        }
    }

    fun dispatch(command: PlaybackCommand) {
        runOnMain { dispatchOnMain(command) }
    }

    private fun dispatchOnMain(command: PlaybackCommand) {
        when (command) {
            is PlaybackCommand.PlayQueue -> playQueue(command.items, command.index)
            is PlaybackCommand.PreviewAutoSkip -> previewAutoSkip(
                items = command.queue,
                index = command.index,
                startMs = command.startMs,
                endMs = command.endMs,
            )
            PlaybackCommand.CancelAutoSkipPreview -> cancelAutoSkipPreview()
            is PlaybackCommand.JumpToItem -> jumpToItem(command.index)
            PlaybackCommand.Play -> play()
            PlaybackCommand.Pause -> pause()
            PlaybackCommand.PersistPosition -> persistCurrentMemory()
            is PlaybackCommand.SetAutoSkipMarking -> setAutoSkipMarking(command.audioKey)
            PlaybackCommand.Next -> next()
            PlaybackCommand.Previous -> previous()
            is PlaybackCommand.SeekTo -> seekTo(command.positionMs)
            is PlaybackCommand.SeekBy -> seekTo(currentPosition() + command.deltaMs)
            is PlaybackCommand.RemoveItems -> removeItems(command.keys)
            is PlaybackCommand.ReplaceItem -> replaceItems(mapOf(command.oldKey to command.item))
            is PlaybackCommand.ReplaceItems -> replaceItems(command.itemsByKey)
            is PlaybackCommand.SetPlayMode -> setPlayMode(command.repeatMode, command.shuffleEnabled)
            is PlaybackCommand.StartTimer -> startTimer(command.durationMs)
            PlaybackCommand.StopTimer -> stopTimer()
        }
    }

    fun onPlayerEvent(event: PlayerEvent) {
        runOnMain { onPlayerEventOnMain(event) }
    }

    fun persistCurrentPosition() {
        runOnMain { persistCurrentMemory() }
    }

    private fun onPlayerEventOnMain(event: PlayerEvent) {
        if (event.generation != currentGeneration) return
        when (event) {
            is PlayerEvent.Prepared -> onPrepared(event)
            is PlayerEvent.SeekCompleted -> onSeekCompleted()
            is PlayerEvent.Completed -> handleTerminal(failed = false)
            is PlayerEvent.Failed -> handleTerminal(failed = true)
        }
    }

    fun close() {
        contentValidationToken++
        mainHandler.removeCallbacks(tick)
        tickScheduled = false
        persistCurrentMemory()
        releasePlayer()
        player = null
    }

    private fun playQueue(items: List<AudioItem>, index: Int) {
        if (items.isEmpty()) return
        consecutiveLoadFailures = 0
        selectTrack(
            index = index,
            shouldPlay = true,
            restartAutomaticTimer = true,
            targetQueue = items.toList(),
        )
    }

    private fun jumpToItem(index: Int) {
        if (index !in queue.indices) return
        consecutiveLoadFailures = 0
        selectTrack(
            index = index,
            shouldPlay = true,
            restartAutomaticTimer = true,
        )
    }

    private fun previewAutoSkip(items: List<AudioItem>, index: Int, startMs: Long, endMs: Long) {
        val start = startMs.coerceAtLeast(0L)
        val end = endMs.coerceAtLeast(0L)
        if (items.isEmpty() || end <= start) return
        persistCurrentMemory()
        queue = items.toList()
        currentIndex = index.coerceIn(0, queue.lastIndex)
        consecutiveLoadFailures = 0
        val preview = AutoSkipPreview(queue[currentIndex].key, start, end)
        autoSkipPreview = preview
        savedPositionMs = preview.playFromMs
        canRememberPosition = false
        pendingSeekMs = null
        persistQueue()
        desiredPlaying = true
        loadCurrent()
    }

    private fun cancelAutoSkipPreview() {
        if (autoSkipPreview == null) return
        contentValidationToken++
        desiredPlaying = false
        pausePlayer()
        autoSkipPreview = null
        publishState()
    }

    private fun play() {
        if (queue.isEmpty()) return
        startAutomaticTimer()
        desiredPlaying = true
        if (player?.isPrepared != true) {
            loadCurrent()
            return
        }
        validateCurrentItem { changed ->
            if (changed) {
                loadCurrentInternal()
            } else {
                requestLoudnessAnalysis()
                playPrepared()
            }
        }
    }

    private fun playPrepared(initialPositionMs: Long? = null) {
        val currentPlayer = player ?: return
        val position = initialPositionMs ?: currentPosition()
        val skipTarget = autoSkip.targetAt(queue[currentIndex], position, currentDuration(), autoSkipPreview)
        if (skipTarget != null) {
            seekPlayer(skipTarget)
        } else if (initialPositionMs != null && initialPositionMs > 0L) {
            seekPlayer(initialPositionMs)
        }
        checkTimer()
        if (!desiredPlaying) return
        if (!currentPlayer.isPlaying() || skipTarget != null) {
            terminalHandled = false
            restartFadeIn(startImmediately = true)
        }
        if (!currentPlayer.play()) {
            desiredPlaying = false
            publishState()
            return
        }
        canRememberPosition = autoSkipPreview == null
        lastPositionPersistedAtMs = SystemClock.elapsedRealtime()
        scheduleTick()
        publishState()
        onPlaybackStarted()
    }

    private fun pause() {
        contentValidationToken++
        desiredPlaying = false
        pausePlayer()
        persistCurrentMemory()
        publishState()
    }

    private fun pausePlayer() {
        player?.let { currentPlayer ->
            if (currentPlayer.isPrepared) {
                savedPositionMs = currentPosition()
                currentPlayer.pause()
            } else {
                savedPositionMs = pendingSeekMs ?: savedPositionMs
            }
        }
    }

    private fun next() {
        consecutiveLoadFailures = 0
        advance(manual = true)
    }

    private fun previous() {
        if (queue.isEmpty()) return
        consecutiveLoadFailures = 0
        val shouldPlay = desiredPlaying || player?.isPlaying() == true
        when (
            val move = queueNavigator.previous(
                queueSize = queue.size,
                currentIndex = currentIndex,
                repeatMode = settingsRepository.state.value.repeatMode,
            )
        ) {
            is QueueMove.Select -> {
                selectTrack(
                    index = move.index,
                    shouldPlay = shouldPlay,
                    restartAutomaticTimer = shouldPlay,
                )
            }

            QueueMove.Stop -> Unit
        }
    }

    private fun seekTo(positionMs: Long) {
        val target = positionMs.coerceIn(0L, currentDuration())
        canRememberPosition = autoSkipPreview == null
        val wasPlaying = player?.isPlaying() == true
        seekPlayer(target)
        restartFadeIn(startImmediately = wasPlaying)
        persistCurrentMemory()
        publishState()
    }

    private fun seekPlayer(target: Long) {
        savedPositionMs = target
        pendingSeekMs = target
        player?.seekTo(target)
    }

    private fun setPlayMode(repeatMode: Int, shuffleEnabled: Boolean) {
        settingsRepository.updateRepeatMode(repeatMode)
        settingsRepository.updateShuffleEnabled(shuffleEnabled)
        publishState()
    }

    private fun setAutoSkipMarking(audioKey: String?) {
        autoSkipMarkingAudioKey = audioKey
    }

    private fun startTimer(
        durationMs: Long,
        source: TimerSource = TimerSource.MANUAL,
    ) {
        timerState = sleepTimer.start(durationMs, source)
        scheduleTick()
        publishState()
    }

    private fun stopTimer() {
        timerState = sleepTimer.stop()
        publishState()
    }

    private fun releasePlayer() {
        if (currentGeneration == null) return
        currentGeneration = null
        player?.release()
        output.reset(null)
    }

    private fun loadCurrent() {
        // Validation can read the whole file. Retire the previous media and its callbacks first.
        releasePlayer()
        output.reset(queue[currentIndex])
        publishState()
        validateCurrentItem { loadCurrentInternal() }
    }

    private fun loadCurrentInternal() {
        val item = queue.getOrNull(currentIndex) ?: return
        val currentPlayer = player ?: return
        requestLoudnessAnalysis()
        output.reset(item)
        terminalHandled = false
        currentGeneration = currentPlayer.load(item.uri)
        publishState()
    }

    private fun validateCurrentItem(onValidated: (Boolean) -> Unit) {
        val item = queue.getOrNull(currentIndex) ?: return
        val token = ++contentValidationToken
        libraryRepository.refreshAudioForPlayback(item) { refreshed, fileChanged ->
            if (token != contentValidationToken || queue.getOrNull(currentIndex)?.key != item.key) {
                return@refreshAudioForPlayback
            }
            val itemUpdated = refreshed != item
            if (itemUpdated) {
                queue = queue.mapIndexed { index, queuedItem ->
                    if (index == currentIndex && queuedItem.key == item.key) refreshed else queuedItem
                }
                if (fileChanged) resetForChangedContent()
                persistQueue()
            }
            onValidated(fileChanged)
        }
    }

    private fun selectTrack(
        index: Int,
        shouldPlay: Boolean,
        restartAutomaticTimer: Boolean,
        targetQueue: List<AudioItem> = queue,
        saveCurrentMemory: Boolean = true,
    ) {
        if (targetQueue.isEmpty()) return
        if (saveCurrentMemory) persistCurrentMemory()
        autoSkipPreview = null
        queue = targetQueue
        currentIndex = index.coerceIn(0, queue.lastIndex)
        canRememberPosition = false
        savedPositionMs = memoryPositionFor(queue[currentIndex])
        pendingSeekMs = null
        desiredPlaying = shouldPlay
        persistQueue()
        loadCurrent()
        if (restartAutomaticTimer) startAutomaticTimer()
    }

    private fun replaceItems(itemsByKey: Map<String, AudioItem>) {
        if (itemsByKey.isEmpty() || queue.isEmpty()) return
        val oldCurrent = queue[currentIndex]
        val nextQueue = queue.map { itemsByKey[it.key] ?: it }
        if (nextQueue == queue) return
        val current = nextQueue[currentIndex]
        val changed = oldCurrent.contentChangedTo(current)
        val reload = changed || oldCurrent.uri != current.uri
        if (reload && !changed) persistCurrentMemory()
        if (changed) {
            resetForChangedContent()
        } else if (reload) {
            savedPositionMs = if (currentGeneration == null && !canRememberPosition && savedPositionMs == 0L) {
                memoryPositionFor(current)
            } else {
                currentPosition()
            }
            autoSkipPreview = autoSkipPreview?.copy(audioKey = current.key)
            pendingSeekMs = null
        }
        queue = nextQueue
        persistQueue()
        if (reload) {
            loadCurrent()
        } else {
            requestLoudnessAnalysis()
            output.update(player, current)
            publishState()
        }
    }

    private fun AudioItem.contentChangedTo(other: AudioItem): Boolean =
        contentHash != null && other.contentHash != null && contentHash != other.contentHash

    private fun resetForChangedContent() {
        savedPositionMs = 0L
        pendingSeekMs = null
        canRememberPosition = false
        autoSkipMarkingAudioKey = null
        autoSkipPreview = null
    }

    private fun onSeekCompleted() {
        pendingSeekMs?.let { target ->
            savedPositionMs = target
            pendingSeekMs = null
        }
        publishState()
    }

    private fun removeItems(keys: Set<String>) {
        if (keys.isEmpty() || queue.isEmpty()) return
        val currentItem = queue.getOrNull(currentIndex)
        val currentWasRemoved = currentItem?.key in keys
        val wasPlaying = desiredPlaying || player?.isPlaying() == true
        val oldIndex = currentIndex
        val nextQueue = queue.filterNot { it.key in keys }
        if (nextQueue.size == queue.size) return
        if (nextQueue.isEmpty()) {
            contentValidationToken++
            desiredPlaying = false
            releasePlayer()
            canRememberPosition = false
            autoSkipPreview = null
            timerState = sleepTimer.stop()
            queue = emptyList()
            currentIndex = -1
            savedPositionMs = 0L
            pendingSeekMs = null
            persistQueue()
            publishState()
            return
        }
        val removedBeforeCurrent = queue.take(oldIndex).count { it.key in keys }
        val nextIndex = (oldIndex - removedBeforeCurrent).coerceAtMost(nextQueue.lastIndex)
        if (currentWasRemoved) {
            selectTrack(
                index = nextIndex,
                shouldPlay = wasPlaying,
                restartAutomaticTimer = wasPlaying,
                targetQueue = nextQueue,
                saveCurrentMemory = false,
            )
        } else {
            queue = nextQueue
            currentIndex = nextIndex
            persistQueue()
            publishState()
        }
    }

    private fun onPrepared(event: PlayerEvent.Prepared) {
        consecutiveLoadFailures = 0
        val target = (pendingSeekMs ?: savedPositionMs).coerceIn(0L, event.durationMs.coerceAtLeast(0L))
        savedPositionMs = target
        pendingSeekMs = null
        if (desiredPlaying) {
            playPrepared(initialPositionMs = target)
        } else {
            if (target > 0L) seekPlayer(target)
            restartFadeIn(startImmediately = false)
            publishState()
        }
    }

    private fun handleTerminal(failed: Boolean) {
        if (terminalHandled) return
        terminalHandled = true
        val stopForTimer = sleepTimer.shouldStopAtTrackEnd(timerState)
        if (stopForTimer) timerState = sleepTimer.stop()
        if (autoSkipPreview?.audioKey == queue.getOrNull(currentIndex)?.key) {
            if (player?.isPrepared == true) savedPositionMs = player?.positionMs() ?: savedPositionMs
            desiredPlaying = false
            autoSkipPreview = null
            player?.pause()
            publishState()
            return
        }
        if (!failed && autoSkipMarkingAudioKey == queue.getOrNull(currentIndex)?.key) {
            pauseAtTrackEnd()
            return
        }
        if (failed) consecutiveLoadFailures++
        if (player?.isPrepared == true) savedPositionMs = player?.positionMs() ?: savedPositionMs
        if (failed) {
            persistCurrentMemory()
        } else {
            clearCurrentMemory()
        }
        releasePlayer()
        if (stopForTimer || (failed && consecutiveLoadFailures >= queue.size)) {
            desiredPlaying = false
            publishState()
        } else {
            advance(manual = false)
        }
    }

    private fun advance(manual: Boolean) {
        if (queue.isEmpty()) return
        val settings = settingsRepository.state.value
        val wasPlaying = player?.isPlaying() == true
        val shouldPlay = desiredPlaying || wasPlaying
        when (
            val move = queueNavigator.next(
                queueSize = queue.size,
                currentIndex = currentIndex,
                repeatMode = settings.repeatMode,
                shuffle = settings.shuffleEnabled,
                automatic = !manual,
            )
        ) {
            is QueueMove.Select -> {
                selectTrack(
                    index = move.index,
                    shouldPlay = shouldPlay,
                    restartAutomaticTimer = manual && shouldPlay,
                    saveCurrentMemory = manual,
                )
            }

            QueueMove.Stop -> {
                desiredPlaying = false
                pausePlayer()
                if (manual) persistCurrentMemory()
                publishState()
            }
        }
    }

    private fun startAutomaticTimer() {
        val settings = settingsRepository.state.value
        if (settings.timerEnabled && timerState.source != TimerSource.MANUAL) {
            startTimer(settings.timerDurationMs, TimerSource.AUTOMATIC)
        }
    }

    private fun checkTimer() {
        when (
            sleepTimer.check(
                state = timerState,
                isPlaying = player?.isPlaying() == true,
                waitForCurrentEnd = settingsRepository.state.value.waitForCurrentEnd,
            )
        ) {
            TimerDecision.None -> Unit
            TimerDecision.StopNow -> {
                timerState = sleepTimer.stop()
                pause()
            }

            TimerDecision.WaitForTrackEnd -> {
                timerState = timerState.copy(expireAt = 0L, waitingForTrackEnd = true)
            }
        }
    }

    private fun pauseAtTrackEnd() {
        val currentPlayer = player
        val duration = currentPlayer?.durationMs()?.coerceAtLeast(0L) ?: 0L
        val position = currentPlayer?.positionMs()?.coerceAtLeast(0L) ?: savedPositionMs
        val endPosition = duration.takeIf { it > 0L } ?: maxOf(position, savedPositionMs)

        desiredPlaying = false
        savedPositionMs = endPosition
        if (currentPlayer?.isPrepared == true) {
            pendingSeekMs = endPosition.takeIf { it > 0L }
            pendingSeekMs?.let(currentPlayer::seekTo)
            currentPlayer.pause()
        } else {
            pendingSeekMs = null
        }
        clearCurrentMemory()
        publishState()
    }

    private fun checkAutoSkip() {
        if (player?.isPlaying() != true) return
        val target = autoSkip.targetAt(queue[currentIndex], currentPosition(), currentDuration(), autoSkipPreview)
            ?: return
        seekPlayer(target)
        restartFadeIn(startImmediately = true)
    }

    private fun checkAutoSkipPreview() {
        val preview = autoSkipPreview ?: return
        val currentPlayer = player ?: return
        if (!currentPlayer.isPrepared || !currentPlayer.isPlaying()) return
        val duration = currentPlayer.durationMs().coerceAtLeast(0L)
        val stopAt = preview.stopAt(duration)
        if (currentPosition() >= stopAt) {
            seekPlayer(stopAt)
            currentPlayer.pause()
            desiredPlaying = false
            autoSkipPreview = null
        }
    }

    private fun restartFadeIn(startImmediately: Boolean) {
        val currentPlayer = player ?: return
        if (!currentPlayer.isPrepared) return
        output.startFade(currentPlayer, startImmediately)
        if (output.transitioning) {
            mainHandler.removeCallbacks(tick)
            tickScheduled = false
            scheduleTick()
        }
    }

    private fun requestLoudnessAnalysis() {
        if (!settingsRepository.state.value.loudnessEnabled ||
            (!desiredPlaying && player?.isPlaying() != true)
        ) return
        queue.getOrNull(currentIndex)?.let(loudnessRepository::ensureAnalysis)
    }

    private fun scheduleTick() {
        if (!tickScheduled) {
            tickScheduled = true
            mainHandler.postDelayed(
                tick,
                if (output.transitioning) 50L else 500L,
            )
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun currentPosition(): Long = pendingSeekMs
        ?: if (player?.isPrepared == true) player?.positionMs() ?: savedPositionMs else savedPositionMs

    private fun currentDuration(): Long = if (player?.isPrepared == true) {
        player?.durationMs() ?: 0L
    } else {
        queue.getOrNull(currentIndex)?.durationMs ?: 0L
    }

    private fun memoryPositionFor(item: AudioItem): Long {
        val settings = settingsRepository.state.value
        if (!settings.memoryPlaybackEnabled) return 0L
        return playbackMemoryRepository.resumePosition(item, settings.memoryExpirationDays)
    }

    private fun persistCurrentMemory() {
        if (!canRememberPosition || !settingsRepository.state.value.memoryPlaybackEnabled) return
        val item = queue.getOrNull(currentIndex) ?: return
        playbackMemoryRepository.save(item.uri.toString(), currentPosition(), currentDuration())
        lastPositionPersistedAtMs = SystemClock.elapsedRealtime()
    }

    private fun clearCurrentMemory() {
        canRememberPosition = false
        queue.getOrNull(currentIndex)?.let { playbackMemoryRepository.clear(it.uri.toString()) }
    }

    private fun persistQueue() {
        if (queue.isEmpty()) {
            playbackStore.clearSnapshot()
        } else {
            playbackStore.writeSnapshot(PlaybackSnapshot(queue, currentIndex))
        }
    }

    private fun persistPositionIfNeeded() {
        if (player?.isPlaying() == true &&
            SystemClock.elapsedRealtime() - lastPositionPersistedAtMs >= POSITION_PERSIST_INTERVAL_MS
        ) {
            persistCurrentMemory()
        }
    }

    private fun publishState() {
        val settings = settingsRepository.state.value
        _state.value = PlaybackState(
            queue = queue,
            currentIndex = currentIndex,
            positionMs = currentPosition().coerceAtLeast(0L),
            durationMs = currentDuration().coerceAtLeast(0L),
            isPlaying = player?.isPlaying() == true,
            repeatMode = settings.repeatMode,
            shuffleEnabled = settings.shuffleEnabled,
            timerExpireAt = timerState.expireAt,
            activeTimerDurationMs = timerState.durationMs,
            timerRemainingMs = sleepTimer.remainingMs(timerState),
            timerWaitingForEnd = timerState.waitingForTrackEnd,
            loudnessDebug = output.debugState(queue.getOrNull(currentIndex)),
        )
    }

    private companion object {
        const val POSITION_PERSIST_INTERVAL_MS = 10_000L
    }
}
