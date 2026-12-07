package com.ai.playtv.ui.tvplayback

import android.content.Context
import android.util.Log
import android.view.Surface
import com.ai.playtv.BuildConfig
import androidx.lifecycle.viewModelScope
import com.ai.playback.AndroidPlayer
import com.ai.playback.CommandResult
import com.ai.playback.PlaybackErrorCode
import com.ai.playback.PlaybackOptions
import com.ai.playback.PlaybackPhase
import com.ai.playback.PlaybackSnapshot
import com.ai.playback.SmbMediaSource
import com.ai.playtv.domain.BaseMviViewModel
import com.ai.playtv.model.contract.tvplayback.TvPlaybackEffect
import com.ai.playtv.model.contract.tvplayback.TvPlaybackEvent
import com.ai.playtv.model.contract.tvplayback.TvPlaybackState
import com.ai.playtv.model.bean.domain.player.DecoderPreference
import com.ai.playtv.model.bean.domain.player.EndAction
import com.ai.playtv.model.bean.domain.player.PlaybackSpeeds
import com.ai.playtv.model.bean.domain.player.PlayerMediaInfo
import com.ai.playtv.model.bean.domain.player.PlayerPreferences
import com.ai.playtv.model.bean.domain.player.PlayerTrack
import com.ai.playtv.model.bean.domain.player.SleepTimer
import com.ai.playtv.model.bean.domain.source.ImportedSource
import com.ai.playtv.model.bean.domain.source.MAX_IMPORTED_SOURCES
import com.ai.playtv.model.bean.domain.source.SourceHistoryEntry
import com.ai.playtv.model.repository.emby.EmbyBrowseError
import com.ai.playtv.model.repository.emby.EmbyBrowseException
import com.ai.playtv.model.repository.source.SourceHistoryRefresher
import com.ai.playtv.model.repository.source.SourceRepository
import com.ai.playtv.model.repository.source.sourceHttpStatus
import com.ai.playtv.di.NetworkDependencies
import com.ai.playtv.di.SourceDiscoveryOwner
import com.ai.playtv.model.manager.source.SourceDiscoverySession
import com.ai.playtv.model.storage.player.PlayerSettingsStore
import com.ai.playtv.model.storage.playback.PlaybackProgressStore
import com.ai.playtv.model.bean.domain.playback.PlaybackProgress
import com.ai.playtv.model.storage.source.SourceHistoryStore
import android.os.SystemClock
import com.ai.playback.DecoderMode
import com.ai.playback.SeekMode
import kotlin.math.abs
import kotlinx.coroutines.delay
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Debug-only session; all player and surface commands are issued on main. */
class TvPlaybackViewModel(private val appContext: Context, private val repository: SourceRepository,
    private val network: NetworkDependencies, private val initialSources: List<ImportedSource>, partial: Boolean,
    private val discoveryOwner: SourceDiscoveryOwner? = null, private val sessionId: String? = null,
    private val session: SourceDiscoverySession? = null, private val history: SourceHistoryStore? = null,
    private val historyId: String? = null, private val initialItemId: String? = null,
    /**
     * Set when opened from a folder of the source's disk page: the playlist is that folder's files
     * only, and the source is not scanned again here because the disk page already does.
     */
    private val historyFolder: List<String>? = null,
    /** Player preferences kept between pages; null keeps the defaults for this page only. */
    private val settings: PlayerSettingsStore? = null,
    /**
     * Records where each item of a saved source or signed-in media server was last watched.
     */
    private val progress: PlaybackProgressStore? = null,
    /** Position to continue [initialItemId] from (the desktop's "continue watching"); 0 starts at the beginning. */
    private val initialStartMs: Long = 0L,
    /** Stable source/user identity for progress, separate from the history lookup. */
    private val progressSourceId: String? = historyId,
    /** Resolves a local SMB file using the saved directory identity. No URL probe or watch history. */
    private val smbResolver: (suspend (ImportedSource) -> SmbMediaSource)? = null,
    /**
     * Set for Emby playlists: returns a fresh stream URL for an item when it starts. Those URLs
     * may be local-network HTTP and carry the access token, so they are loaded with
     * [AndroidPlayer.loadNetwork] and never logged or stored.
     */
    private val streamResolver: (suspend (ImportedSource) -> String)? = null) :
    BaseMviViewModel<TvPlaybackState, TvPlaybackEvent, TvPlaybackEffect>(TvPlaybackState(
        imported = initialSources, importPartial = partial,
        activeId = initialSources.firstOrNull { BuildConfig.TEST_WEBM_CANDIDATE || it.url != KNOWN_CRASHING_WEBM }?.id,
        activeName = initialSources.firstOrNull { BuildConfig.TEST_WEBM_CANDIDATE || it.url != KNOWN_CRASHING_WEBM }?.name,
    )) {
    companion object {
        const val KNOWN_CRASHING_WEBM = "https://raw.githubusercontent.com/mediaelement/mediaelement-files/master/big_buck_bunny.webm"
        private const val PROBE_TIMEOUT_MS = 8_000L
        private const val DECODER_SETTLE_MS = 600L
        private const val RESUME_TOLERANCE_MS = 250L
        /** How often a playing item's position is saved; pausing, switching and leaving also save it. */
        private const val PROGRESS_INTERVAL_MS = 10_000L
    }
    private var player: AndroidPlayer? = null
    private var surface: Surface? = null
    private var background = false
    private var lastPhase: PlaybackPhase? = null
    private var sourceGeneration = 0L
    /** Once a load has a subtitle choice, later snapshots must respect that choice, including Off. */
    private data class SubtitleChoice(val generation: Long, val automatic: Boolean)
    private var subtitleChoice: SubtitleChoice? = null
    private var importedSource: ImportedSource? = null
    private var requestedSource: ImportedSource? = null
    private var selectionJob: Job? = null
    private val historyRefreshActive = AtomicBoolean(true)
    private val historyRefreshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var historyRefreshToken: Pair<String, String>? = null
    /** Address handed to the player for the current source; null for resolver (Emby) streams, which are never probed. */
    private var loadedUrl: String? = null
    private var probeGeneration = -1L
    private var probedUnreachable = false
    private var probeJob: Job? = null
    private var sleepJob: Job? = null
    private var decoderJob: Job? = null
    /** Start position asked of the load in flight, so a reload before it plays resumes there too. */
    private var requestedStartMs = 0L
    /** Position a reload (decoder change) should continue from, until the new load has reached it. */
    private var pendingResume: Pair<String, Long>? = null
    private var resumeAttemptGeneration: Long? = null
    private var progressReadFailed = false
    /** Generation and value of the last speed / loop request, so each is asked once per programme. */
    private var speedRequest: Pair<Long, Double>? = null
    private var loopRequest: Pair<Long, Boolean>? = null
    private var endedGeneration = -1L
    /** Latest position of the current saved-source item, not yet written when newer than [progressSavedAtMs]. */
    private var pendingProgress: PlaybackProgress? = null
    private var progressSavedAtMs = 0L
    private var savedProgress: PlaybackProgress? = null
    /** Progress writes outlive the page so the position at leaving is kept. */
    private val progressScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var progressWrite: Job? = null

    init {
        if (settings != null) viewModelScope.launch {
            val saved = try { settings.load() } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            if (saved != null) setState { copy(preferences = saved) }
        }
        if (history != null) viewModelScope.launch {
            history.state.collect { snapshot -> setState { copy(historyFailed = snapshot.failed) } }
        }
        if (session != null) viewModelScope.launch {
            var errorReported = false
            session.state.collect { snapshot ->
                if (!errorReported && snapshot.error == "HTTP_403") {
                    errorReported = true
                    setEffect(TvPlaybackEffect.ServerForbidden)
                }
                setState { copy(imported = snapshot.result?.items ?: imported,
                    importPartial = snapshot.result?.partial == true,
                    discoveryRunning = snapshot.running,
                    discoveryFailed = snapshot.error != null,
                    discoveryRateLimited = snapshot.error == "RATE_LIMIT" || snapshot.result?.rateLimited == true) }
            }
        }
        viewModelScope.launch {
            try {
                val restored = historyId?.let { id ->
                    history?.find(id) ?: throw IOException("History unavailable")
                }
                val restoredItems = restored?.items?.let { items ->
                    if (historyFolder == null) items else items.filter { it.folder.orEmpty() == historyFolder }
                }
                val startSources = restoredItems ?: initialSources
                val playable = startSources.filter { BuildConfig.TEST_WEBM_CANDIDATE || it.url != KNOWN_CRASHING_WEBM }
                val firstSource = if (initialItemId == null) playable.firstOrNull()
                    else playable.firstOrNull { it.id == initialItemId }
                if (firstSource == null && (restored == null || startSources.isNotEmpty() || initialItemId != null))
                    throw IOException("Source unavailable")
                if (restored != null) setState { copy(imported = startSources, importPartial = restored.partial && historyFolder == null,
                    activeId = firstSource?.id, activeName = firstSource?.name) }
                if (restored != null && historyFolder == null) refreshHistory(restored)
                val created = AndroidPlayer.create(appContext)
                player = created
                surface?.let { report(created.setSurface(it)) }
                firstSource?.let { source ->
                    val explicit = initialStartMs.takeIf { it > 0 && source.id == initialItemId } ?: 0L
                    selectImported(source, explicit, restoreSaved = explicit == 0L)
                }
                created.state.collect { snapshot ->
                    if (snapshot.generation != sourceGeneration) return@collect
                    if (lastPhase != snapshot.phase) {
                        Log.i("PlayTvPreview", "phase=${snapshot.phase} failure=${snapshot.failure?.code} diagnostic=${snapshot.failure?.diagnostic}")
                        lastPhase = snapshot.phase
                    }
                    if (snapshot.failure?.mayBeUnreachable() == true && probeGeneration != snapshot.generation)
                        probeReachability(snapshot.generation)
                    val unreachable = probedUnreachable && probeGeneration == snapshot.generation && snapshot.failure != null
                    applySettings(created, snapshot)
                    applyDefaultSubtitle(created, snapshot)
                    val automaticSubtitleFailure = snapshot.phase != PlaybackPhase.FAILED &&
                        snapshot.failure?.code == PlaybackErrorCode.SUBTITLE_UNAVAILABLE &&
                        subtitleChoice == SubtitleChoice(snapshot.generation, automatic = true)
                    val info = snapshot.mediaInfo
                    val adjustable = snapshot.seekable && (snapshot.durationMs ?: 0L) > 0 &&
                        snapshot.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED, PlaybackPhase.BUFFERING)
                    setState { copy(adjustable = adjustable,
                        audioTracks = snapshot.audioTracks.map { PlayerTrack(it.index, it.title, it.language, it.codec) },
                        audioIndex = snapshot.selectedAudioTrackIndex,
                        subtitleTracks = snapshot.subtitleTracks.map { PlayerTrack(it.index, it.title, it.language, it.codec) },
                        subtitleIndex = snapshot.selectedSubtitleTrackIndex,
                        subtitleText = snapshot.subtitleCue?.text?.takeIf { snapshot.selectedSubtitleTrackIndex != null && it.isNotBlank() },
                        videoAspect = info?.displayAspectRatio?.takeIf { it.isFinite() && it > 0 },
                        media = PlayerMediaInfo(info?.videoWidth, info?.videoHeight, info?.videoCodec, info?.frameRate,
                            info?.audioCodec, info?.audioChannels, info?.audioSampleRateHz,
                            snapshot.decoders.firstOrNull { it.video }?.hardware)) }
                    // Before the end action: playing the next item makes this programme's snapshots stale.
                    noteProgress(snapshot)
                    if (snapshot.phase == PlaybackPhase.ENDED && endedGeneration != snapshot.generation) {
                        endedGeneration = snapshot.generation
                        onEnded()
                    }
                    setState { copy(phase = snapshot.phase.name, positionMs = snapshot.positionMs,
                        durationMs = snapshot.durationMs, seekable = snapshot.seekable, bufferedPercent = snapshot.bufferedPercent,
                        error = when {
                            unreachable -> SOURCE_UNREACHABLE
                            automaticSubtitleFailure -> null
                            else -> playbackFailureReason(snapshot.failure)
                        },
                        hideVideo = hideVideo && !(snapshot.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED) &&
                            (snapshot.mediaInfo?.videoStreamCount ?: 0) > 0),
                        audioWithoutVideo = snapshot.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED, PlaybackPhase.BUFFERING) &&
                            snapshot.failure == null && snapshot.mediaInfo?.let { it.audioStreamCount > 0 && it.videoStreamCount == 0 } == true) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e("PlayTvPreview", "initialization failed: ${error.javaClass.simpleName}")
                setState { copy(phase = "FAILED", error = "INITIALIZATION_FAILED") }
            }
        }
    }

    fun attachSurface(value: Surface?) {
        surface = value
        player?.let { report(it.setSurface(value)) }
    }

    override fun onEvent(event: TvPlaybackEvent) {
        if (event == TvPlaybackEvent.Background) background = true
        if (onSettingEvent(event)) return
        val activePlayer = player ?: run {
            if (event !is TvPlaybackEvent.Background) setState { copy(error = "PLAYER_NOT_READY") }
            return
        }
        if (currentState.sourceResolving && event !is TvPlaybackEvent.SelectImported && event != TvPlaybackEvent.Background) return
        if (event == TvPlaybackEvent.Toggle && currentState.phase == "FAILED" && requestedSource != null) {
            selectImported(requestedSource!!)
            return
        }
        when (event) {
            TvPlaybackEvent.Toggle -> when (activePlayer.state.value.phase) {
                PlaybackPhase.PLAYING, PlaybackPhase.BUFFERING, PlaybackPhase.PREPARING -> report(activePlayer.pause())
                PlaybackPhase.PAUSED -> report(activePlayer.play())
                PlaybackPhase.IDLE, PlaybackPhase.ENDED, PlaybackPhase.FAILED ->
                    (requestedSource ?: importedSource)?.let { selectImported(it) }
                else -> Unit
            }
            is TvPlaybackEvent.SetPlaying -> {
                if (event.playing && !background) report(activePlayer.play())
                else if (!event.playing) report(activePlayer.pause())
            }
            is TvPlaybackEvent.Seek -> {
                val snapshot = activePlayer.state.value
                if (snapshot.seekable && snapshot.durationMs != null) {
                    pendingResume = null
                    resumeAttemptGeneration = null
                    progressReadFailed = false
                    val position = (snapshot.positionMs + event.deltaMs).coerceIn(0, snapshot.durationMs!!)
                    report(activePlayer.seekTo(position))
                }
            }
            is TvPlaybackEvent.SeekTo -> {
                val snapshot = activePlayer.state.value
                val duration = snapshot.durationMs
                if (snapshot.seekable && duration != null && duration > 0) {
                    pendingResume = null
                    resumeAttemptGeneration = null
                    progressReadFailed = false
                    report(activePlayer.seekTo(event.positionMs.coerceIn(0L, duration)))
                }
            }
            is TvPlaybackEvent.SelectImported -> selectImported(event.source, restoreSaved = true)
            TvPlaybackEvent.Background -> {
                background = true
                // The process may be ended while in the background: keep the position reached so far.
                saveProgress()
                if (activePlayer.state.value.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.BUFFERING, PlaybackPhase.PREPARING)) {
                    report(activePlayer.pause())
                }
            }
            // Settings events were handled by onSettingEvent before the player checks.
            else -> Unit
        }
    }
    fun foreground() { background = false }
    private fun refreshHistory(entry: SourceHistoryEntry) {
        val store = history ?: return
        val token = UUID.randomUUID().toString()
        historyRefreshToken = entry.input to token
        setState { copy(discoveryRunning = true, discoveryFailed = false, discoveryRateLimited = false) }
        historyRefreshScope.launch {
            try {
                val outcome = SourceHistoryRefresher(repository, store).refresh(entry, token, historyRefreshActive::get) { update ->
                    setState {
                        if (!historyRefreshActive.get()) return@setState this
                        val updated = update.items.associateBy { it.id }
                        val combined = (imported.map { updated[it.id] ?: it } + update.items).distinctBy { it.id }
                        copy(imported = combined.take(MAX_IMPORTED_SOURCES),
                            importPartial = importPartial || update.partial || combined.size > MAX_IMPORTED_SOURCES,
                            discoveryRateLimited = update.rateLimited)
                    }
                }
                val saved = outcome?.saved
                setState {
                    if (!historyRefreshActive.get()) this
                    else if (saved == null) copy(discoveryRunning = false, discoveryFailed = true)
                    else copy(imported = saved.items, importPartial = saved.partial,
                        discoveryRunning = false, discoveryRateLimited = outcome.result.rateLimited)
                }
            } catch (cancelled: CancellationException) {
                setState { if (historyRefreshActive.get()) copy(discoveryRunning = false, discoveryFailed = true) else this }
                throw cancelled
            }
            catch (_: Exception) { setState { if (historyRefreshActive.get()) copy(discoveryRunning = false, discoveryFailed = true) else this } }
        }
    }
    private fun selectImported(source: ImportedSource, startPositionMs: Long = 0L, restoreSaved: Boolean = false) {
        val activePlayer = player ?: return
        saveProgress()
        pendingProgress = null
        progressSavedAtMs = SystemClock.elapsedRealtime()
        val hadPreviousSource = requestedSource != null
        val previousGeneration = activePlayer.state.value.generation
        val stop = if (hadPreviousSource) activePlayer.stop() else null
        requestedStartMs = startPositionMs
        pendingResume = null
        resumeAttemptGeneration = null
        progressReadFailed = false
        selectionJob?.cancel()
        probeJob?.cancel()
        probedUnreachable = false
        probeGeneration = -1L
        loadedUrl = null
        requestedSource = source
        sourceGeneration = -1L
        setState { copy(activeId = source.id, activeName = source.name, sourceResolving = true,
            phase = "PREPARING", positionMs = 0, durationMs = null, seekable = false, bufferedPercent = 0,
            error = null, audioWithoutVideo = false, hideVideo = true,
            subtitleTracks = emptyList(), subtitleIndex = null, subtitleText = null) }
        if (stop is CommandResult.Rejected) {
            Log.w("PlayTvPreview", "stop rejected: ${stop.failure.code}")
            setState { copy(sourceResolving = false, phase = "FAILED", error = "STOP_FAILED") }
            return
        }
        selectionJob = viewModelScope.launch {
            try {
                if (hadPreviousSource) {
                    val stopped = withTimeoutOrNull(10_000L) {
                        activePlayer.state.first { it.generation == previousGeneration && it.phase == PlaybackPhase.IDLE }
                    }
                    if (stopped == null) {
                        Log.w("PlayTvPreview", "stop confirmation timed out")
                        setState { copy(sourceResolving = false, phase = "FAILED", error = "STOP_FAILED") }
                        return@launch
                    }
                }
                val saved = if (restoreSaved && progress != null && progressSourceId != null) {
                    try {
                        // A just-finished write for this item must be visible before the lookup.
                        progressWrite?.join()
                        progress.find(progressSourceId, source.id)?.positionMs ?: 0L
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) {
                        Log.w("PlayTvPreview", "progress read failed: ${error.javaClass.simpleName}")
                        progressReadFailed = true
                        0L
                    }
                } else 0L
                val resume = if (startPositionMs > 0) startPositionMs else saved
                requestedStartMs = resume
                pendingResume = if (resume > 0) source.id to resume else null
                val resolver = streamResolver
                // The start position is applied with an ordinary seek once the programme can seek (see
                // applySettings): on network loads the player's own start position left the reported
                // position counting from zero while the picture had moved.
                // Resolving the stream can suspend while the activity moves to the background.
                fun options() = PlaybackOptions(decoderMode = currentState.preferences.decoder.toSdk(), playWhenReady = !background)
                val result = if (resolver != null) activePlayer.loadNetwork(resolver(source), options())
                    else if (smbResolver != null) activePlayer.loadSmb(smbResolver.invoke(source), options())
                    else repository.playbackUrl(source.url).let { url -> loadedUrl = url; activePlayer.loadHttps(url, options()) }
                if (result is CommandResult.Accepted) {
                    importedSource = source
                    sourceGeneration = activePlayer.state.value.generation
                    setState { copy(activeId = source.id, activeName = source.name, phase = "PREPARING", positionMs = 0, sourceResolving = false,
                        durationMs = null, seekable = false, bufferedPercent = 0, error = null, audioWithoutVideo = false) }
                } else setState { copy(sourceResolving = false, phase = "FAILED") }
                report(result)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                Log.w("PlayTvPreview", "source resolution failed: ${error.javaClass.simpleName}")
                val reason = when ((error as? EmbyBrowseException)?.reason) {
                    EmbyBrowseError.NOT_FOUND -> SOURCE_UNAVAILABLE
                    EmbyBrowseError.NO_STREAM -> EMBY_NO_STREAM
                    EmbyBrowseError.SIGNED_OUT -> EMBY_SIGNED_OUT
                    else -> resolutionFailureReason(error.sourceHttpStatus(), error.isUnreachable())
                }
                setState { copy(sourceResolving = false, phase = "FAILED", error = reason) }
                if (error.sourceHttpStatus() == 403) setEffect(TvPlaybackEffect.ServerForbidden)
            }
        }
    }
    /** Settings events; true when [event] was one. They do not need a loaded programme. */
    private fun onSettingEvent(event: TvPlaybackEvent): Boolean {
        val activePlayer = player
        when (event) {
            is TvPlaybackEvent.SetPictureMode -> savePreferences { copy(picture = event.mode) }
            is TvPlaybackEvent.SetSubtitleSize -> savePreferences { copy(subtitleSize = event.size) }
            is TvPlaybackEvent.SetEndAction -> {
                savePreferences { copy(endAction = event.action) }
                activePlayer?.let { applySettings(it, it.state.value) }
            }
            is TvPlaybackEvent.SetDecoder -> {
                if (event.decoder == currentState.preferences.decoder) return true
                savePreferences { copy(decoder = event.decoder) }
                // The decoder is chosen at load: load the current programme again where it is. Stepping
                // through several decoders with ◀ ▶ reloads once, after the last step.
                val snapshot = activePlayer?.state?.value
                val playing = snapshot != null && snapshot.generation == sourceGeneration && snapshot.seekable &&
                    snapshot.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED, PlaybackPhase.BUFFERING)
                val resume = if (playing) snapshot.positionMs else requestedStartMs
                decoderJob?.cancel()
                decoderJob = viewModelScope.launch {
                    delay(DECODER_SETTLE_MS)
                    (requestedSource ?: importedSource)?.let { source ->
                        pendingResume = if (resume > 0) source.id to resume else null
                        selectImported(source, resume)
                    }
                }
            }
            is TvPlaybackEvent.SetSpeed -> {
                val speed = event.speed.coerceIn(PlaybackSpeeds.all.first(), PlaybackSpeeds.all.last())
                if (!currentState.adjustable || activePlayer == null) { setEffect(TvPlaybackEffect.SettingRejected("SPEED")); return true }
                setState { copy(speed = speed) }
                speedRequest = null
                applySettings(activePlayer, activePlayer.state.value)
            }
            is TvPlaybackEvent.SelectAudioTrack -> {
                val snapshot = activePlayer?.state?.value
                val track = snapshot?.audioTracks?.firstOrNull { it.index == event.index }
                if (track == null || activePlayer.selectAudioTrack(track) is CommandResult.Rejected)
                    setEffect(TvPlaybackEffect.SettingRejected("AUDIO"))
            }
            is TvPlaybackEvent.SelectSubtitleTrack -> {
                val snapshot = activePlayer?.state?.value
                val track = event.index?.let { index -> snapshot?.subtitleTracks?.firstOrNull { it.index == index } }
                if (snapshot == null || snapshot.generation != sourceGeneration ||
                    (event.index != null && track == null) ||
                    activePlayer.selectSubtitleTrack(track) is CommandResult.Rejected) {
                    setEffect(TvPlaybackEffect.SettingRejected("SUBTITLE"))
                } else {
                    subtitleChoice = SubtitleChoice(snapshot.generation, automatic = false)
                }
            }
            is TvPlaybackEvent.SetSleepTimer -> {
                setSleep(event.timer)
                activePlayer?.let { applySettings(it, it.state.value) }
            }
            else -> return false
        }
        return true
    }

    private fun savePreferences(change: PlayerPreferences.() -> PlayerPreferences) {
        val updated = currentState.preferences.change()
        setState { copy(preferences = updated) }
        val store = settings ?: return
        viewModelScope.launch {
            try { store.save(updated) } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { setEffect(TvPlaybackEffect.SettingRejected("SAVE")) }
        }
    }

    private fun applyDefaultSubtitle(activePlayer: AndroidPlayer, snapshot: PlaybackSnapshot) {
        if (subtitleChoice?.generation == snapshot.generation ||
            snapshot.phase !in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED)) return
        if (snapshot.pendingSubtitleTrack != null || snapshot.selectedSubtitleTrackIndex != null) {
            subtitleChoice = SubtitleChoice(snapshot.generation, automatic = false)
            return
        }
        val firstTrack = snapshot.subtitleTracks.firstOrNull { !it.external } ?: return
        subtitleChoice = SubtitleChoice(snapshot.generation, automatic = true)
        val result = activePlayer.selectSubtitleTrack(firstTrack)
        if (result is CommandResult.Rejected) {
            Log.w("PlayTvPreview", "default subtitle selection rejected: ${result.failure.code}")
        }
    }

    /**
     * Speed and whole-programme loop are cleared by every load, so ask for them again once the new
     * programme can take them (prepared, seekable, known length). Each request is made once per
     * programme; a refusal is reported, not retried.
     */
    private fun applySettings(activePlayer: AndroidPlayer, snapshot: PlaybackSnapshot) {
        if (snapshot.generation != sourceGeneration || !snapshot.seekable || (snapshot.durationMs ?: 0L) <= 0 ||
            snapshot.phase !in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED)) return
        // Keep the saved value protected until the player reports that the seek has taken effect.
        pendingResume?.let { (id, target) ->
            val bounded = target.coerceIn(0L, snapshot.durationMs ?: 0L)
            when {
                id != importedSource?.id -> pendingResume = null
                snapshot.positionMs > 0 && snapshot.positionMs >= bounded - RESUME_TOLERANCE_MS -> pendingResume = null
                resumeAttemptGeneration != snapshot.generation -> {
                    resumeAttemptGeneration = snapshot.generation
                    val result = activePlayer.seekTo(bounded, SeekMode.ACCURATE)
                    Log.i("PlayTvPreview", "resume seek result=${(result as? CommandResult.Rejected)?.failure?.code ?: "accepted"}")
                    if (result is CommandResult.Rejected) report(result)
                }
            }
        }
        val speed = currentState.speed
        if (abs(snapshot.speed - speed) > 0.001 && speedRequest != snapshot.generation to speed) {
            speedRequest = snapshot.generation to speed
            if (activePlayer.setSpeed(speed) is CommandResult.Rejected) setEffect(TvPlaybackEffect.SettingRejected("SPEED"))
        }
        // "Close at the end of this programme" needs the programme to end, so it pauses the loop.
        val loop = currentState.preferences.endAction == EndAction.REPEAT && currentState.sleep != SleepTimer.END_OF_ITEM
        val looping = snapshot.loop?.wholeVideo == true
        if (loop != looping && loopRequest != snapshot.generation to loop) {
            loopRequest = snapshot.generation to loop
            if (activePlayer.setVideoLoop(loop) is CommandResult.Rejected && loop) setEffect(TvPlaybackEffect.SettingRejected("LOOP"))
        }
    }

    /** The current programme played to its end: sleep, next, repeat or stop, in that order of precedence. */
    private fun onEnded() {
        if (currentState.sleep == SleepTimer.END_OF_ITEM) { finishSleep(); return }
        val current = importedSource ?: return
        when (currentState.preferences.endAction) {
            EndAction.NEXT -> nextPlayable(currentState.imported, current.id) {
                BuildConfig.TEST_WEBM_CANDIDATE || it.url != KNOWN_CRASHING_WEBM
            }?.let { selectImported(it) }
            // Normally the loop restarts by itself; this covers a programme that refused the loop.
            EndAction.REPEAT -> selectImported(current)
            EndAction.STOP -> Unit
        }
    }

    private fun setSleep(timer: SleepTimer) {
        sleepJob?.cancel()
        val minutes = timer.minutes
        val at = minutes?.let { SystemClock.elapsedRealtime() + it * 60_000L }
        setState { copy(sleep = timer, sleepAtElapsedMs = at) }
        if (at != null) sleepJob = viewModelScope.launch {
            delay(at - SystemClock.elapsedRealtime())
            finishSleep()
        }
    }

    private fun finishSleep() {
        sleepJob?.cancel()
        player?.pause()
        setState { copy(sleep = SleepTimer.OFF, sleepAtElapsedMs = null) }
        setEffect(TvPlaybackEffect.SleepFinished)
    }

    /**
     * The player failed in a way that is either "no connection" or "the server answered with an error"
     * ([mayBeUnreachable]). Open the same address once with the app's own client: no answer within
     * [PROBE_TIMEOUT_MS], or a connection failure, shows the unreachable message; any HTTP answer keeps
     * the generic one. The page stays failed meanwhile. The app's client follows the system proxy and
     * the player does not, so behind such a proxy the probe can succeed and the message stays generic.
     */
    private fun probeReachability(generation: Long) {
        probeGeneration = generation
        probedUnreachable = false
        val url = loadedUrl ?: return
        probeJob?.cancel()
        probeJob = viewModelScope.launch {
            val failure = try {
                val answered = withTimeoutOrNull(PROBE_TIMEOUT_MS) { repository.probe(url); true }
                if (answered == true) null else SocketTimeoutException("no answer within the probe time")
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { error }
            val unreachable = probeShowsUnreachable(failure)
            Log.i("PlayTvPreview", "reachability probe: unreachable=$unreachable")
            if (!unreachable || probeGeneration != generation || sourceGeneration != generation) return@launch
            probedUnreachable = true
            setState { if (phase == "FAILED") copy(error = SOURCE_UNREACHABLE) else this }
        }
    }
    private fun report(result: CommandResult) {
        if (result is CommandResult.Rejected) {
            Log.w("PlayTvPreview", "command rejected: ${result.failure.code}")
            setState { copy(error = result.failure.code.name) }
        }
    }
    /**
     * Remembers the current item's position for the desktop row: only items of a saved source, only
     * once the programme plays, and not before a requested resume has been applied (the position
     * still counts from the start then). An ended programme counts as fully watched.
     */
    private fun noteProgress(snapshot: com.ai.playback.PlaybackSnapshot) {
        val sourceId = progressSourceId ?: return
        if (progress == null || progressReadFailed) return
        val item = importedSource ?: return
        // Once the page is in the background the programme is paused and its position cannot move; what the
        // player reports while the page is torn down (stopping, losing its surface) may read 0 and must not
        // replace the position at leaving.
        if (background) return
        if (snapshot.generation != sourceGeneration || pendingResume?.first == item.id) return
        val ended = snapshot.phase == PlaybackPhase.ENDED
        if (!ended && snapshot.phase !in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED, PlaybackPhase.BUFFERING)) return
        val duration = snapshot.durationMs?.takeIf { snapshot.seekable && it > 0 }
        val previous = pendingProgress
        // Once this item's length is known, a snapshot without it is transient (the player stopping when
        // the page closes, or reloading): keep the last real position instead of recording it as live at 0.
        if (duration == null && previous?.itemId == item.id && previous.durationMs != null) return
        val position = when { duration == null -> 0L; ended -> duration; else -> snapshot.positionMs.coerceIn(0L, duration) }
        if (previous != null && previous.itemId == item.id && previous.positionMs == position && previous.durationMs == duration) return
        pendingProgress = PlaybackProgress(sourceId, item.id, position, duration, System.currentTimeMillis())
        // The first save waits one interval, so a resume seek still settling is not written as the start.
        if (ended || snapshot.phase == PlaybackPhase.PAUSED && previous?.itemId == item.id ||
            SystemClock.elapsedRealtime() - progressSavedAtMs >= PROGRESS_INTERVAL_MS) saveProgress()
    }

    private fun saveProgress() {
        val entry = pendingProgress ?: return
        val store = progress ?: return
        if (savedProgress == entry) return
        progressSavedAtMs = SystemClock.elapsedRealtime()
        savedProgress = entry
        val earlier = progressWrite
        // Chained so the position at leaving is never overwritten by an earlier, slower write.
        progressWrite = progressScope.launch {
            earlier?.join()
            try { store.record(entry) } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { Log.w("PlayTvPreview", "progress save failed: ${error.javaClass.simpleName}") }
        }
    }
    override fun onCleared() {
        saveProgress()
        selectionJob?.cancel()
        probeJob?.cancel()
        historyRefreshActive.set(false)
        historyRefreshToken?.let { (input, token) -> history?.end(input, token) }
        CoroutineScope(Dispatchers.IO).launch { historyRefreshScope.cancel() }
        if (sessionId != null) discoveryOwner?.close(sessionId)
        network.close()
        surface = null
        player?.close()
        player = null
        super.onCleared()
    }
}

private fun DecoderPreference.toSdk(): DecoderMode = when (this) {
    DecoderPreference.AUTO -> DecoderMode.AUTO
    DecoderPreference.HARDWARE -> DecoderMode.HARDWARE_ONLY
    DecoderPreference.SOFTWARE -> DecoderMode.SOFTWARE_ONLY
}

/** The first item after [currentId] that [playable] accepts; null at the end of the list. */
internal fun nextPlayable(items: List<ImportedSource>, currentId: String, playable: (ImportedSource) -> Boolean): ImportedSource? {
    val start = items.indexOfFirst { it.id == currentId }
    if (start < 0) return null
    return items.drop(start + 1).firstOrNull(playable)
}
