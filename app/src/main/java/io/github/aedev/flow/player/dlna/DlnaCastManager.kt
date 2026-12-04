package io.github.aedev.flow.player.dlna

import android.content.Context
import android.util.Log
import io.github.aedev.flow.data.local.ViewHistory
import io.github.aedev.flow.player.stream.VideoCodecUtils
import io.github.aedev.flow.player.stream.model.AudioStream
import io.github.aedev.flow.player.stream.model.VideoStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * DLNA/UPnP casting engine — zero Google Play Services dependencies.
 *
 * ## Protocol overview
 *  1. **SSDP discovery** — sends an M-SEARCH UDP multicast to 239.255.255.250:1900 and
 *     listens for UPnP AVTransport services.
 *  2. **Device description** — fetches the device description XML over HTTP and locates
 *     the control URL for the `urn:schemas-upnp-org:service:AVTransport:1` service.
 *  3. **SOAP control** — sends SetAVTransportURI, Play, Pause, and Stop actions to the
 *     control URL; no external library required.
 *
 * All network calls are made on [Dispatchers.IO]; state is exposed as [StateFlow]s so
 * Compose can collect them directly.
 */
object DlnaCastManager {
    /**
     * gx8: the video a cast is playing. Its TV position is written back as the video's watch
     * progress when the cast ends, so the app resumes where the TV stopped.
     */
    data class CastMediaInfo(
        val videoId: String,
        val title: String,
        val thumbnailUrl: String = "",
        val channelName: String = "",
        val channelId: String = "",
        val isMusic: Boolean = false,
        val isShort: Boolean = false,
    )

    private const val TAG = "DlnaCastManager"

    /** gx8: everything a seek does, in one filterable tag for a logcat. */
    private const val SEEK_TAG = "DlnaSeek"
    private const val STOP_TIMEOUT_MS = 5_000L
    private const val SEGMENTED_START_TIMEOUT_MS = 10_000L
    private const val MUXED_START_TIMEOUT_MS = 30_000L
    private const val SEEK_TOLERANCE_S = 4L

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val http =
        OkHttpClient
            .Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()

    private val _devices = MutableStateFlow<List<DlnaDevice>>(emptyList())
    val devices: StateFlow<List<DlnaDevice>> = _devices.asStateFlow()

    private val _currentDevice = MutableStateFlow<DlnaDevice?>(null)
    val currentDevice: StateFlow<DlnaDevice?> = _currentDevice.asStateFlow()

    private val _isDiscovering = MutableStateFlow(false)
    val isDiscovering: StateFlow<Boolean> = _isDiscovering.asStateFlow()

    val isCasting: Boolean get() = _currentDevice.value != null

    private var discoveryJob: Job? = null
    private val discovery = SsdpDiscovery(http, scope)
    internal val transport = DlnaTransport(http)

    private val proxy = StreamProxyServer.getInstance()

    private var castMedia: CastMediaInfo? = null

    private val _castPosition = MutableStateFlow(0L)
    val castPosition: StateFlow<Long> = _castPosition.asStateFlow()

    private val _castDuration = MutableStateFlow(0L)
    val castDuration: StateFlow<Long> = _castDuration.asStateFlow()

    private val _castPlaying = MutableStateFlow(false)
    /** What the remote bar shows: the renderer's play/pause state as this app last set it. */
    val castPlaying: StateFlow<Boolean> = _castPlaying.asStateFlow()

    private val _tvOnly = MutableStateFlow(true)
    /** TV-only mode: the phone stays silent and paused while the TV plays. On by default. */
    val tvOnly: StateFlow<Boolean> = _tvOnly.asStateFlow()

    fun setTvOnly(on: Boolean) {
        _tvOnly.value = on
    }

    private val _bubbleVisible = MutableStateFlow(true)
    /** Whether the floating remote bubble is on screen; toggled from the panel or the notification. */
    val bubbleVisible: StateFlow<Boolean> = _bubbleVisible.asStateFlow()

    private val _overlayBubble = MutableStateFlow(false)
    /** True when the floating remote lives in the system overlay service (draw-over-apps granted). */
    val overlayBubble: StateFlow<Boolean> = _overlayBubble.asStateFlow()

    fun setBubbleVisible(visible: Boolean) {
        _bubbleVisible.value = visible
        syncBubbleService()
    }

    fun toggleBubble() {
        _bubbleVisible.value = !_bubbleVisible.value
        syncBubbleService()
    }

    /**
     * Keeps the cast session service running for the whole cast (it holds the process alive in
     * the background) and lets it show the overlay bubble only when the toggle and the
     * draw-over-apps grant allow it.
     */
    private fun syncBubbleService() {
        val context = appContext ?: return
        val casting = _currentDevice.value != null
        _overlayBubble.value = casting && _bubbleVisible.value && CastBubbleService.isAvailable(context)
        if (casting) CastBubbleService.start(context) else CastBubbleService.stop(context)
    }

    private val _phoneMuted = MutableStateFlow(true)
    /** Phone-audio mute while casting: the TV keeps its sound, the phone stays silent. */
    val phoneMuted: StateFlow<Boolean> = _phoneMuted.asStateFlow()

    fun setPhoneMuted(muted: Boolean) {
        _phoneMuted.value = muted
        applyPhoneMute()
    }

    private fun applyPhoneMute() = setPlayerVolumeOnMain(if (_phoneMuted.value) 0f else 1f)

    // ExoPlayer may only be touched from its application thread; the cast coroutines run on IO.
    private fun setPlayerVolumeOnMain(volume: Float) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching {
                io.github.aedev.flow.player.EnhancedPlayerManager
                    .getInstance()
                    .getPlayer()
                    ?.volume = volume
            }
        }
    }

    private val _phonePictureOff = MutableStateFlow(false)
    /** Phone-picture switch while casting: the player area goes black, the TV keeps playing. */
    val phonePictureOff: StateFlow<Boolean> = _phonePictureOff.asStateFlow()

    fun setPhonePictureOff(off: Boolean) {
        _phonePictureOff.value = off
    }

    private fun resetRemoteOptions() {
        _tvOnly.value = true
        appContext?.let { CastBubblePrefs.ensureInit(it) }
        _bubbleVisible.value = CastBubblePrefs.enabled.value
        _phoneMuted.value = true
        _phonePictureOff.value = false
        volumeBeforeMute = -1
    }

    // Volume the mute button returns to; the renderer's level before it was muted.
    private var volumeBeforeMute = -1

    /** Mutes the TV, or unmutes it back to the level it had before muting. */
    fun toggleCastMute() {
        val current = _castVolume.value
        if (current < 0) return
        if (current > 0) {
            volumeBeforeMute = current
            setCastVolume(0)
        } else {
            setCastVolume(if (volumeBeforeMute > 0) volumeBeforeMute else 20)
        }
    }

    private val _castVolume = MutableStateFlow(-1)
    /** The renderer's volume (0-100), or -1 while unknown / on renderers without volume control. */
    val castVolume: StateFlow<Int> = _castVolume.asStateFlow()

    private var positionPollingJob: Job? = null

    private val _castsSong = MutableStateFlow(false)

    /** Whether the current cast is the music queue's song, which [DlnaMusicDriver] follows itself. */
    val castsSong: StateFlow<Boolean> = _castsSong.asStateFlow()

    private enum class CastMode { SEGMENTED_AV1, SEGMENTED, WHOLE_FILE, MUXED }

    // In memory only: the first cast to a renderer after an app start probes the ladder again.
    private val failedCastModes = ConcurrentHashMap<String, MutableSet<CastMode>>()
    private var castJob: Job? = null

    // ── Discovery ──────────────────────────────────────────────────────────────

    /** Searches the network with [SsdpDiscovery] and lists each renderer once it is resolved. */
    private var appContext: Context? = null

    fun startDiscovery(context: Context) {
        appContext = context.applicationContext
        CastLog.init(context)
        discoveryJob?.cancel()
        _devices.value = emptyList()

        // Start the proxy server when discovery begins
        proxy.start()

        discoveryJob =
            scope.launch {
                _isDiscovering.value = true
                try {
                    discovery.discover(context, ::addResolvedDevice)
                } finally {
                    _isDiscovering.value = false
                }
            }
    }

    fun stopDiscovery() {
        discoveryJob?.cancel()
        discoveryJob = null
        _isDiscovering.value = false
    }

    private fun addResolvedDevice(resolved: DlnaDevice) {
        val current = _devices.value.toMutableList()
        val idx = current.indexOfFirst { it.usn.substringBefore("::") == resolved.usn.substringBefore("::") }
        if (idx >= 0) current[idx] = resolved else current.add(resolved)
        _devices.value = current
    }

    // ── Control ────────────────────────────────────────────────────────────────

    /**
     * Casts video to a DLNA renderer.
     *
     * YouTube's googlevideo.com URLs are IP-locked and session-bound.
     * DLNA renderers can't fetch them directly (403 Forbidden).
     * The proxy runs on the phone and relays the stream, so the renderer
     * connects to the phone instead of YouTube.
     *
     * Tries each [CastMode] in order, skipping those a renderer already failed: AV1 goes above
     * 1080p but most renderers can't decode it, segmented fMP4 HLS starts in seconds but older
     * renderers can't play it, single-segment HLS works there but downloads the whole file first,
     * and a pre-muxed stream (or [currentPlayerUrl]) is the last resort.
     *
     * @param currentPlayerUrl the currently-playing media URI, supplied by the caller so this
     *   manager stays decoupled from the player engine; used as a last-resort fallback.
     * @return false when the video has no stream a renderer can be sent, so nothing is cast.
     */
    fun castStreamInfo(
        device: DlnaDevice,
        title: String,
        currentPlayerUrl: String?,
        videoOnlyStreams: List<VideoStream>,
        audioStreams: List<AudioStream>,
        muxedStreams: List<VideoStream>,
        durationSeconds: Long,
        media: CastMediaInfo? = null,
        onAllFailed: () -> Unit = {},
    ): Boolean {
        // Renderers fail playlists that mix codecs, so each playlist carries a single variant.
        fun bestVariants(codecKey: String): List<CastStreamVariant> =
            listOfNotNull(
                videoOnlyStreams
                    .filter { it.height > 0 && !(it.content ?: it.url).isNullOrEmpty() }
                    .filter { VideoCodecUtils.codecKeyFromStream(it) == codecKey }
                    // Renderers start on the first variant listed, and each one is probed before they get the playlist.
                    .maxByOrNull { VideoCodecUtils.qualityHeightFromStream(it) },
            ).map { stream ->
                CastStreamVariant(
                    url = stream.content ?: stream.url ?: "",
                    width = stream.width.takeIf { it > 0 } ?: (stream.height * 16 / 9),
                    height = stream.height,
                    bitrate = stream.bitrate.takeIf { it > 0 } ?: 2_500_000,
                    mime = "video/mp4",
                    codec = stream.codec?.takeIf { it.isNotBlank() } ?: "avc1.64001F",
                    segmentRanges = stream.castSegmentRanges(),
                )
            }
        val videoVariants = bestVariants("h264")
        // H.264 stops at 1080p, so AV1 is only worth trying when it goes higher.
        val av1Variants = bestVariants("av1").filter { it.height > (videoVariants.firstOrNull()?.height ?: 0) }

        val bestAudio =
            audioStreams
                .filter {
                    val mime = it.format?.mimeType ?: ""
                    mime.contains("mp4") || mime.contains("m4a") || mime.contains("aac")
                }.maxByOrNull { it.bitrate }

        val audioUrl = bestAudio?.let { it.content ?: it.url }
        val audioBitrate = bestAudio?.bitrate?.takeIf { it > 0 } ?: 128_000
        val audioCodec = bestAudio?.codec?.takeIf { it?.isNotBlank() == true } ?: "mp4a.40.2"
        val audioMime =
            bestAudio?.format?.mimeType?.let {
                if (it.contains("mp4") || it.contains("m4a")) "audio/mp4" else it
            } ?: "audio/mp4"

        val bestMuxed =
            muxedStreams
                .filter { it.height > 0 }
                .maxByOrNull { VideoCodecUtils.qualityHeightFromStream(it) }
        val muxedUrl =
            (bestMuxed?.let { it.content ?: it.url } ?: currentPlayerUrl)
                ?.takeIf { it.isNotEmpty() && !it.startsWith("local://") }

        val audioSegmentRanges = bestAudio?.castSegmentRanges()
        val canHls = videoVariants.isNotEmpty() && audioUrl != null
        val modes =
            listOfNotNull(
                CastMode.SEGMENTED_AV1.takeIf { canHls && av1Variants.firstOrNull()?.segmentRanges != null && audioSegmentRanges != null },
                CastMode.SEGMENTED.takeIf { canHls && videoVariants.first().segmentRanges != null && audioSegmentRanges != null },
                CastMode.WHOLE_FILE.takeIf { canHls },
                CastMode.MUXED.takeIf { muxedUrl != null },
            )
        val deviceKey = device.usn.substringBefore("::")
        // A mode is skipped only once it failed on this renderer, never because a video lacked it.
        val ladder = (modes - failedCastModes[deviceKey].orEmpty()).ifEmpty { modes }
        if (ladder.isEmpty()) return false

        _castDuration.value = durationSeconds * 1000
        castMedia = media
        resetRemoteOptions()
        castJob?.cancel()
        _castsSong.value = false
        castJob =
            scope.launch {
                val host = castHost(device)
                for (mode in ladder) {
                    val (variants, audioRanges) =
                        when (mode) {
                            CastMode.SEGMENTED_AV1 -> av1Variants to audioSegmentRanges
                            CastMode.SEGMENTED -> videoVariants to audioSegmentRanges
                            else -> videoVariants.map { it.copy(segmentRanges = null) } to null
                        }
                    // A video that can't be registered says nothing about the renderer, so it isn't remembered.
                    val (castUrl, contentType) =
                        try {
                            when (mode) {
                                CastMode.MUXED -> {
                                    val type = CastXml.guessContentType(muxedUrl!!, "video/mp4")
                                    proxy.registerStream(muxedUrl, host, type) to type
                                }

                                else -> {
                                    proxy.registerHlsCast(
                                        host = host,
                                        videoVariants = variants,
                                        audioUrl = audioUrl!!,
                                        audioMime = audioMime,
                                        audioBitrate = audioBitrate,
                                        audioCodec = audioCodec,
                                        audioSegmentRanges = audioRanges,
                                        durationSeconds = durationSeconds,
                                    ) to "application/vnd.apple.mpegurl"
                                }
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Cast $mode registration failed: ${e.message}")
                            continue
                        }
                    Log.i(TAG, "Casting $mode: $castUrl")
                    // Registration blocks, so a newer cast or stop() may have cancelled this one meanwhile.
                    ensureActive()
                    try {
                        startCast(device, CastItem(title), castUrl, contentType)
                        val startTimeoutMs = if (mode == CastMode.MUXED) MUXED_START_TIMEOUT_MS else SEGMENTED_START_TIMEOUT_MS
                        if (awaitPlaying(device, startTimeoutMs)) return@launch
                        Log.w(TAG, "Renderer did not start $mode within ${SEGMENTED_START_TIMEOUT_MS}ms, falling back")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(TAG, "Cast $mode failed: ${e.message}")
                    }
                    failedCastModes.getOrPut(deviceKey) { ConcurrentHashMap.newKeySet() } += mode
                }
                positionPollingJob?.cancel()
                runCatching { transport.stop(device) }
                castMedia = null
                _currentDevice.value = null
                _castPlaying.value = false
                _castVolume.value = -1
                _bubbleVisible.value = true
                _phoneMuted.value = true
                _phonePictureOff.value = false
                CastNotification.hide()
                _overlayBubble.value = false
                appContext?.let { CastBubbleService.stop(it) }
                onAllFailed()
            }
        return true
    }

    /**
     * Plays one song of the music queue on [device]. [DlnaMusicDriver] asks the renderer for its
     * state when it needs to, so no position poll runs here.
     */
    internal suspend fun castSong(
        device: DlnaDevice,
        url: String,
        contentType: String,
        item: CastItem,
    ) {
        castJob?.cancel()
        positionPollingJob?.cancel()
        // A song cast has no video row to save progress into.
        castMedia = null
        _castsSong.value = true
        withContext(Dispatchers.IO) { startCast(device, item, url, contentType, pollPosition = false) }
    }

    /** The renderer's transport state and position, or null when it didn't answer. */
    internal fun status(device: DlnaDevice): CastStatus? {
        val state = transport.state(device) ?: return null
        val position = runCatching { transport.position(device) }.getOrNull()
        return CastStatus(state, position?.position?.times(1000), position?.duration?.times(1000))
    }

    internal fun hostFor(device: DlnaDevice): String = castHost(device)

    /** The address the renderer can reach this phone on, for the stream URLs it is handed. */
    private fun castHost(device: DlnaDevice): String =
        CastNetwork.advertisedHostFor(
            rendererIp = runCatching { URL(device.location).host }.getOrNull(),
            addresses = CastNetwork.localAddresses(),
            answeredOn = device.localHost,
        ) ?: "127.0.0.1"

    private suspend fun startCast(
        device: DlnaDevice,
        item: CastItem,
        castUrl: String,
        contentType: String,
        pollPosition: Boolean = true,
    ) {
        // Renderers still holding a previous session reject SetAVTransportURI with UPnP 701.
        runCatching { transport.stop(device) }
        // Some only finish stopping after answering, and still reject the URI until then.
        withTimeoutOrNull(STOP_TIMEOUT_MS) {
            while (transport.state(device).let { it != null && it != "STOPPED" && it != "NO_MEDIA_PRESENT" }) delay(500)
        }
        transport.setUri(device, castUrl, CastXml.didlLite(castUrl, item, contentType))
        delay(500)
        // Renderers that buffer before answering can time Play out and still start playback.
        runCatching { transport.play(device) }.onFailure { Log.w(TAG, "Play failed: ${it.message}") }
        _currentDevice.value = device
        _castPlaying.value = true
        if (pollPosition) refreshCastVolume()
        if (pollPosition) startPositionPolling(device)
        // Remote-control extras must never decide whether the cast counts as started.
        if (pollPosition) runCatching { appContext?.let { CastNotification.show(it, item.title) } }.onFailure { Log.w(TAG, "notification failed: ${it.message}") }
        if (pollPosition) runCatching { syncBubbleService() }.onFailure { Log.w(TAG, "bubble service failed: ${it.message}") }
        if (pollPosition) runCatching { applyPhoneMute() }
    }

    private suspend fun awaitPlaying(
        device: DlnaDevice,
        timeoutMs: Long,
    ): Boolean =
        withTimeoutOrNull(timeoutMs) {
            // A renderer that refuses the stream drops back to STOPPED; waiting out the full timeout wastes seconds.
            var stoppedPolls = 0
            var polls = 0
            var playing = false
            var refused = false
            while (!playing && !refused) {
                val state = transport.state(device)
                polls++
                stoppedPolls = if (state == "STOPPED" || state == "NO_MEDIA_PRESENT") stoppedPolls + 1 else 0
                playing = state == "PLAYING"
                refused = polls >= 4 && stoppedPolls >= 3
                if (!playing && !refused) delay(1_000)
            }
            playing
        } ?: false

    /**
     * gx8: stops the video on the TV but keeps the cast session alive, so the remote and the
     * notice stay up and Disconnect remains a separate, deliberate tap. The position reached is
     * saved first, exactly like a normal cast end.
     */
    fun stopPlayback() {
        val device = _currentDevice.value ?: return
        userStopped = true
        val media = castMedia
        scope.launch {
            runCatching { saveCastProgress(device, media) }
            try {
                transport.stop(device)
            } catch (e: Exception) {
                Log.e(TAG, "stopPlayback failed: ${e.message}")
            }
            _castPlaying.value = false
            _castPosition.value = 0
        }
    }

    fun stop() {
        castJob?.cancel()
        val device = _currentDevice.value ?: return
        val media = castMedia
        castMedia = null
        scope.launch {
            // gx8: write the TV's final position as the video's watch progress before the
            // transport is stopped (after that the renderer reports 0).
            val saved = runCatching { saveCastProgress(device, media) }.getOrNull()
            saved?.let { seekPhonePlayerOnMain(it, media?.videoId) }
            try {
                transport.stop(device)
            } catch (e: Exception) {
                Log.e(TAG, "stop failed: ${e.message}")
            } finally {
                positionPollingJob?.cancel()
                _castsSong.value = false
                _currentDevice.value = null
                _castPlaying.value = false
                _castVolume.value = -1
                _castPosition.value = 0
                _castDuration.value = 0
                resetRemoteOptions()
                CastNotification.hide()
                _overlayBubble.value = false
                appContext?.let { CastBubbleService.stop(it) }
                setPlayerVolumeOnMain(1f)
            }
        }
    }

    /**
     * Stops playback and fully shuts down the proxy server.
     * Call this when the user explicitly disconnects from the device.
     */
    fun disconnect() {
        stop()
        proxy.stop()
    }

    fun pause() {
        val device = _currentDevice.value ?: return
        scope.launch {
            try {
                transport.pause(device)
                _castPlaying.value = false
            } catch (e: Exception) {
                Log.e(TAG, "pause failed: ${e.message}")
            }
        }
    }

    fun resume() {
        val device = _currentDevice.value ?: return
        userStopped = false
        scope.launch {
            try {
                transport.play(device)
                _castPlaying.value = true
            } catch (e: Exception) {
                Log.e(TAG, "resume failed: ${e.message}")
            }
        }
    }

    fun toggleCastPlayback() {
        if (_castPlaying.value) pause() else resume()
    }

    /** Moves the renderer's position by [deltaSeconds] (negative seeks back), clamped to the stream. */
    fun seekRelative(deltaSeconds: Long) {
        val device = _currentDevice.value ?: return
        scope.launch {
            // The target comes from the renderer's live position, never from the cached flow: the
            // cached one comes from the 1 s poll and can lag or freeze.
            val live = positionSecondsOf(device)
            live?.let { _castPosition.value = it * 1000 }
            val base = live ?: (_castPosition.value / 1000)
            val duration = _castDuration.value / 1000
            val raw = base + deltaSeconds
            val target = if (duration > 0) raw.coerceIn(0, duration) else raw.coerceAtLeast(0)
            seekToTarget(device, target, "±${deltaSeconds}s")
        }
    }

    private suspend fun positionSecondsOf(device: DlnaDevice): Long? = runCatching { transport.position(device).position }.getOrNull()

    /** True once the renderer reports a position at, or clearly nearer, [target]. */
    private suspend fun awaitSeekTarget(
        device: DlnaDevice,
        target: Long,
        from: Long?,
    ): Boolean {
        repeat(3) {
            delay(700)
            val now = positionSecondsOf(device)
            if (now != null) {
                val atTarget = kotlin.math.abs(now - target) <= SEEK_TOLERANCE_S
                val nearer = from != null && kotlin.math.abs(now - target) < kotlin.math.abs(from - target) - 1
                if (atTarget || nearer) {
                    _castPosition.value = now * 1000
                    return true
                }
            }
        }
        return false
    }

    /**
     * gx8: every seek goes through here, and it proves what the TV does instead of assuming.
     *
     * The renderer is asked what it supports, then the seek is sent as ABS_TIME, then again while
     * paused, then as REL_TIME. Each attempt logs the exact SOAP request, the renderer's own
     * answer (status code plus body, fault included) and the position it reports afterwards. If
     * none of the three moves it, the user is told the TV ignored the seek; the UI never pretends.
     */
    private suspend fun seekToTarget(
        device: DlnaDevice,
        targetSeconds: Long,
        source: String,
    ) {
        val from = positionSecondsOf(device)
        CastLog.i(SEEK_TAG, "seek($source) target=${targetSeconds}s from=${from}s playing=${_castPlaying.value} duration=${_castDuration.value / 1000}s")
        CastLog.i(SEEK_TAG, "actions: " + transport.raw(device, "GetCurrentTransportActions", "<InstanceID>0</InstanceID>"))
        CastLog.i(SEEK_TAG, "transport: " + transport.raw(device, "GetTransportInfo", "<InstanceID>0</InstanceID>"))
        CastLog.i(SEEK_TAG, "position before: " + transport.raw(device, "GetPositionInfo", "<InstanceID>0</InstanceID>"))

        CastLog.i(SEEK_TAG, "ABS_TIME: " + transport.seekRaw(device, "ABS_TIME", targetSeconds))
        if (awaitSeekTarget(device, targetSeconds, from)) {
            CastLog.i(SEEK_TAG, "ABS_TIME moved the renderer to ${_castPosition.value / 1000}s")
            return
        }

        val wasPlaying = _castPlaying.value
        if (wasPlaying) {
            runCatching { transport.pause(device) }
            delay(600)
        }
        CastLog.i(SEEK_TAG, "paused ABS_TIME: " + transport.seekRaw(device, "ABS_TIME", targetSeconds))
        val pausedWorked = awaitSeekTarget(device, targetSeconds, from)
        if (wasPlaying) runCatching { transport.play(device) }
        if (pausedWorked) {
            CastLog.i(SEEK_TAG, "paused ABS_TIME moved the renderer to ${_castPosition.value / 1000}s")
            return
        }

        CastLog.i(SEEK_TAG, "REL_TIME: " + transport.seekRaw(device, "REL_TIME", targetSeconds))
        if (awaitSeekTarget(device, targetSeconds, from)) {
            CastLog.i(SEEK_TAG, "REL_TIME moved the renderer to ${_castPosition.value / 1000}s")
            return
        }

        CastLog.w(SEEK_TAG, "SEEK REFUSED: renderer stayed at ${positionSecondsOf(device)}s, wanted ${targetSeconds}s")
        notifySeekRefused()
    }

    /** gx8: the seek did not happen, so say so instead of leaving the bar to snap back in silence. */
    private fun notifySeekRefused() {
        val context = appContext ?: return
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching {
                android.widget.Toast
                    .makeText(context, context.getString(io.github.aedev.flow.R.string.dlna_cast_seek_refused), android.widget.Toast.LENGTH_SHORT)
                    .show()
            }
        }
    }

    /** One live position/duration read, so the panel and notification never depend on the poll alone. */
    fun refreshPositionNow() {
        val device = _currentDevice.value ?: return
        scope.launch { runCatching { parsePositionInfo(transport.position(device)) } }
    }

    /** Seeks the renderer to [positionMs]; used by the remote bar's progress slider. */
    fun castSeekTo(positionMs: Long) {
        val device = _currentDevice.value ?: return
        val target = (positionMs / 1000).coerceAtLeast(0)
        scope.launch { seekToTarget(device, target, "bar") }
    }

    fun setCastVolume(volume: Int) {
        val device = _currentDevice.value ?: return
        val clamped = volume.coerceIn(0, 100)
        scope.launch {
            try {
                transport.setVolume(device, clamped)
                _castVolume.value = clamped
            } catch (e: Exception) {
                Log.e(TAG, "setCastVolume failed: ${e.message}")
            }
        }
    }

    private fun refreshCastVolume() {
        val device = _currentDevice.value ?: return
        scope.launch {
            transport.volume(device)?.let { _castVolume.value = it }
        }
    }

    fun seekTo(
        device: DlnaDevice,
        positionSeconds: Long,
    ) {
        scope.launch {
            try {
                transport.seek(device, positionSeconds)
            } catch (e: Exception) {
                Log.e(TAG, "seekTo failed: ${e.message}")
            }
        }
    }

    /**
     * gx8: the renderer's final position, saved as the video's watch progress. Uses a fresh
     * GetPositionInfo when the renderer still answers, and the last polled position otherwise
     * (a dropped connection), so a cast that dies still leaves the right resume point.
     */
    private suspend fun saveCastProgress(
        device: DlnaDevice?,
        media: CastMediaInfo?,
    ): Long? {
        val context = appContext ?: return null
        val info = media ?: return null
        val finalSeconds = device?.let { runCatching { transport.position(it).position }.getOrNull() }
        val positionMs = finalSeconds?.times(1000) ?: _castPosition.value
        if (positionMs <= 0) return null
        val durationMs = _castDuration.value.takeIf { it > 0 } ?: (finalSeconds ?: 0) * 1000
        runCatching {
            ViewHistory.getInstance(context).savePlaybackPosition(
                videoId = info.videoId,
                position = positionMs,
                duration = durationMs,
                title = info.title,
                thumbnailUrl = info.thumbnailUrl,
                channelName = info.channelName,
                channelId = info.channelId,
                isMusic = info.isMusic,
                isShort = info.isShort,
            )
        }.onSuccess {
            Log.i(TAG, "cast progress saved: ${info.videoId} at ${positionMs / 1000}s")
        }.onFailure { Log.w(TAG, "saving cast progress failed: ${it.message}") }
        return positionMs
    }

    /**
     * gx8: after the cast ends the phone player is still where the cast began, so it is moved to
     * where the TV stopped. Otherwise the player's own pause/dispose save would overwrite the
     * position just written with that older one. Only the video that was cast is touched, and
     * only while it is not playing.
     */
    private fun seekPhonePlayerOnMain(
        positionMs: Long,
        videoId: String?,
    ) {
        if (videoId == null || positionMs <= 0) return
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching {
                val manager = io.github.aedev.flow.player.EnhancedPlayerManager.getInstance()
                if (manager.playerState.value.currentVideoId != videoId) return@runCatching
                val player = manager.getPlayer() ?: return@runCatching
                if (!player.isPlaying) player.seekTo(positionMs)
            }
        }
    }

    /** gx8: set when the user taps Stop video, so the TV sitting in STOPPED is expected, not a dropped player. */
    @Volatile
    private var userStopped = false

    private fun startPositionPolling(device: DlnaDevice) {
        userStopped = false
        positionPollingJob?.cancel()
        positionPollingJob =
            scope.launch {
                var failures = 0
                var sawPlayback = false
                var idlePolls = 0
                while (_currentDevice.value != null) {
                    try {
                        parsePositionInfo(transport.position(device))
                        failures = 0
                        // gx8: if the TV leaves its player (STOPPED / NO_MEDIA_PRESENT) after it had
                        // been playing, and the user did not press Stop video, the cast is over:
                        // say so instead of showing "connected" for a TV that gave up.
                        val state = runCatching { transport.state(device) }.getOrNull()
                        if (state == "PLAYING" || state == "PAUSED_PLAYBACK" || state == "TRANSITIONING") {
                            sawPlayback = true
                            idlePolls = 0
                        } else if (sawPlayback && !userStopped && (state == "STOPPED" || state == "NO_MEDIA_PRESENT")) {
                            idlePolls++
                            CastLog.w("DlnaSeek", "TV reports $state ($idlePolls) after playing")
                            if (idlePolls >= 4) {
                                CastLog.w("DlnaSeek", "TV left its player, ending the cast")
                                runCatching { saveCastProgress(null, castMedia) }
                                disconnect()
                                return@launch
                            }
                        } else {
                            idlePolls = 0
                        }
                    } catch (e: Exception) {
                        failures++
                        Log.d(TAG, "Position poll error ($failures): ${e.message}")
                        // gx8: a renderer that stops answering has dropped off the network. Eight
                        // failed polls (each capped by the 8 s transport timeout, so usually a few
                        // seconds) end the cast and save the last known position.
                        if (failures >= 8) {
                            Log.w(TAG, "renderer unreachable, ending the cast and saving progress")
                            runCatching { saveCastProgress(null, castMedia) }
                            disconnect()
                            return@launch
                        }
                    }
                    delay(1000)
                }
            }
    }

    private fun parsePositionInfo(info: CastPosition) {
        // CastPosition is in seconds; the flows and the remote UI work in milliseconds.
        info.position?.let { _castPosition.value = it * 1000 }
        info.duration?.let { if (it > 0) _castDuration.value = it * 1000 }
    }
}
