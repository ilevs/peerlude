package io.github.ilevs.peerlude.cast

import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import io.github.ilevs.peerlude.R
import io.github.ilevs.peerlude.text
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.logging.Logger
import kotlin.math.abs

private const val SYNC_INTERVAL_MS = 2_000L
private const val SCENE_INTERVAL_MS = 200L
private const val MAX_DRIFT_MS = 3_000L

// A TV reports the previous track's position for a moment after a new one is loaded.
private const val SETTLE_MS = 4_000L
private const val NO_SOUND_MS = 30_000L
private const val MAX_FAILURES = 3
private const val LYRICS_RETRY_MS = 5_000L
private const val PLAYABLE_BYTES = 1_000_000L
private const val BYTES_PER_KB = 1_000L

/** The key of a queue item's file name in its metadata extras; the extension tells the TV the format. */
const val FILE_NAME_EXTRA = "file_name"

private val log = Logger.getLogger("peerlude")

// Our own table: Android's MIME map lacks audio/flac before Android 9, and TVs need an exact type.
private val MIME_TYPES =
    mapOf(
        "flac" to "audio/flac",
        "mp3" to "audio/mpeg",
        "m4a" to "audio/mp4",
        "aac" to "audio/aac",
        "ogg" to "audio/ogg",
        "opus" to "audio/ogg",
        "wav" to "audio/wav",
    )

/**
 * Plays the queue on a TV. The phone's player keeps running muted: it still downloads the torrent, moves through
 * the queue and drives the notification, the car and the UI. Each of its tracks, pauses and seeks goes to the TV,
 * and the TV's position pulls the phone's back when they drift apart.
 *
 * With karaoke or the lyrics on the TV plays [karaoke]'s video instead, live: the phone renders the lyrics and the
 * sound it plays, so the TV follows the phone and gets no seeks or pauses.
 */
class CastController(
    private val player: Player,
    private val server: MediaServer,
    private val discovery: Discovery,
    private val scope: CoroutineScope,
    private val karaoke: KaraokeCast,
) {
    private val video = karaoke.video

    /** The lyrics button's state: on, the TV shows the lyrics video, with the track as it plays (karaoke or not). */
    val lyricsOnTv = MutableStateFlow(false)
    private val mutableDevices = MutableStateFlow<List<Renderer>>(emptyList())
    val devices: StateFlow<List<Renderer>> = mutableDevices.asStateFlow()
    private val mutableSearching = MutableStateFlow(false)
    val isSearching: StateFlow<Boolean> = mutableSearching.asStateFlow()
    private val mutableActive = MutableStateFlow<Renderer?>(null)

    /** The TV that plays now, or null for the phone. */
    val active: StateFlow<Renderer?> = mutableActive.asStateFlow()
    private val mutableError = MutableStateFlow<String?>(null)

    /** Why the TV did not do what it was asked, until the UI has shown it. */
    val error: StateFlow<String?> = mutableError.asStateFlow()

    // One TV command at a time, in the order the player made them.
    private val remote = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private var syncJob: Job? = null
    private var loadedAt = 0L
    private var loadedFrom = 0L
    private var isSounding = false

    @Volatile
    private var loadedUrl: String? = null
    private var isSyncing = false
    private var isLive = false

    init {
        player.addListener(
            object : Player.Listener {
                override fun onMediaItemTransition(
                    mediaItem: MediaItem?,
                    reason: Int,
                ) = load()

                override fun onPlayWhenReadyChanged(
                    playWhenReady: Boolean,
                    reason: Int,
                ) {
                    if (!isLive) command { if (playWhenReady) play() else pause() }
                }

                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo,
                    newPosition: Player.PositionInfo,
                    reason: Int,
                ) {
                    val isSeekInTrack = oldPosition.mediaItemIndex == newPosition.mediaItemIndex
                    val isOurs = !isSyncing && !isLive
                    if (reason == Player.DISCONTINUITY_REASON_SEEK && isSeekInTrack && isOurs) {
                        command { seek(newPosition.positionMs) }
                    }
                }
            },
        )
        scope.launch {
            combine(karaoke.isOn, lyricsOnTv) { sings, reads -> sings || reads }.distinctUntilChanged().collect { on ->
                // The address the emulator check fetches the karaoke video from.
                if (on) log.info("karaoke video: ${server.url(video.tsPath, "127.0.0.1")}")
                // The stream to a TV running Peerlude carries the karaoke as it is.
                if (mutableActive.value is PeerludeTv) return@collect
                // A TV switched between the track and the live video in one receiver session stays silent;
                // starting the receiver again, as a reconnect does, plays it.
                if (on != isLive) command { close() }
                isLive = false
                load()
            }
        }
        scope.launch { showScenes() }
    }

    fun search() {
        if (mutableSearching.value) return
        mutableSearching.value = true
        scope.launch {
            mutableDevices.value = discovery.find()
            mutableSearching.value = false
        }
    }

    fun connect(renderer: Renderer) {
        // The TV playing, tapped again in a list found anew: it goes on, not restarted.
        if (isSame(mutableActive.value, renderer)) return
        disconnect()
        mutableActive.value = renderer
        player.volume = 0f
        isLive = false
        load()
        syncJob = scope.launch { sync(renderer) }
    }

    fun disconnect() {
        val renderer = mutableActive.value ?: return
        mutableActive.value = null
        isLive = false
        syncJob?.cancel()
        player.volume = 1f
        scope.launch { withContext(remote) { renderer.close() } }
    }

    internal fun load() {
        val renderer = mutableActive.value ?: return
        when {
            // The live karaoke video goes on across tracks.
            isLive -> Unit

            // A TV running Peerlude is live too: it plays the phone's sound as it streams, the karaoke included.
            renderer is PeerludeTv || karaoke.isOn.value || lyricsOnTv.value -> loadVideo(renderer)

            else -> player.currentMediaItem?.let(::loadTrack)
        }
    }

    private fun loadTrack(item: MediaItem) {
        val metadata = item.mediaMetadata
        val extension =
            metadata.extras
                ?.getString(FILE_NAME_EXTRA)
                ?.substringAfterLast('.', "")
                ?.lowercase()
                .orEmpty()
        val position = player.currentPosition
        loadedAt = SystemClock.elapsedRealtime()
        loadedFrom = position
        isSounding = false
        loadedUrl = null
        command(isLoad = true) {
            val url = server.publish(item.mediaId, mime(extension), extension, localAddressFacing(host))
            loadedUrl = url
            val media =
                CastMedia(
                    url = url,
                    mime = mime(extension),
                    extension = extension,
                    title = metadata.title?.toString().orEmpty(),
                    album = metadata.albumTitle?.toString(),
                    coverUrl = metadata.artworkUri?.toString(),
                )
            load(media, position)
        }
    }

    // DLNA TVs take the transport stream itself; Chromecast and Roku play it as HLS; a TV running Peerlude, the stream.
    private fun loadVideo(renderer: Renderer) {
        isLive = true
        loadedUrl = null
        loadedAt = SystemClock.elapsedRealtime()
        loadedFrom = 0
        isSounding = false
        val isDlna = renderer.kind == "DLNA"
        command(isLoad = true) {
            val url = server.url(if (isDlna) video.tsPath else video.hlsPath, localAddressFacing(host))
            val mime = if (isDlna) "video/mp2t" else "application/x-mpegURL"
            // A TV running Peerlude takes no URL: its load starts the stream.
            load(CastMedia(url, mime, if (isDlna) "ts" else "m3u8", "Karaoke", null, null, isLive = true), 0)
        }
    }

    // While the TV shows the karaoke, keeps the video's track, lyrics and position up to date.
    private suspend fun showScenes() {
        var shown: String? = null
        var withLyrics: String? = null
        var lyricsTriedAt = 0L

        while (currentCoroutineContext().isActive) {
            delay(SCENE_INTERVAL_MS)
            val item = player.currentMediaItem
            if (!isLive || item == null) continue
            val title =
                item.mediaMetadata.title
                    ?.toString()
                    .orEmpty()
            if (item.mediaId != shown) {
                shown = item.mediaId
                lyricsTriedAt = 0L
                video.scene = Scene(title = title)
            }
            // The lyrics are picked by the track's length, unknown until the new track is prepared. A failed fetch
            // (lrclib.net slow or out of reach) is tried again: once given up, a track stayed without words.
            val now = SystemClock.elapsedRealtime()
            if (withLyrics != shown && player.duration > 0 && now - lyricsTriedAt > LYRICS_RETRY_MS) {
                lyricsTriedAt = now
                karaoke.scene(item, title)?.let {
                    withLyrics = shown
                    video.scene = it
                }
            }
            video.scene =
                video.scene.copy(
                    positionMs = player.currentPosition,
                    atMs = SystemClock.elapsedRealtime(),
                    isPlaying = player.isPlaying,
                    durationMs = player.duration.coerceAtLeast(0L),
                )
        }
    }

    private suspend fun sync(renderer: Renderer) {
        var failures = 0
        while (currentCoroutineContext().isActive) {
            delay(SYNC_INTERVAL_MS)
            val answer = withContext(remote) { runCatching { renderer.positionMs() } }
            failures = if (answer.isFailure) failures + 1 else 0
            val known = answer.getOrNull()
            val sinceLoad = SystemClock.elapsedRealtime() - loadedAt
            val url = loadedUrl.takeIf { !isSounding && sinceLoad > NO_SOUND_MS }
            // Silent, out of reach or its player closed: the phone plays again and says why.
            (lostReason(answer, failures) ?: silenceReason(url, url?.let(server::bytesServed)))?.let {
                log.warning("cast: lost, $it")
                mutableError.value = "${renderer.name}: $it"
                disconnect()
                return
            }
            val position = known ?: continue
            if (!isSounding && position > loadedFrom) {
                isSounding = true
                log.info("cast_to_sound_ms=$sinceLoad on ${renderer.kind}")
            }
            // shortcut: a pause from the TV's own remote is not mirrored, the phone just keeps snapping back;
            // read the TV's play state too if that bothers anyone.
            val isDrifting = abs(player.currentPosition - position) > MAX_DRIFT_MS
            val mayPull = sinceLoad > SETTLE_MS && !isLive
            if (mayPull && player.playWhenReady && isDrifting) {
                isSyncing = true
                player.seekTo(position)
                isSyncing = false
            }
        }
    }

    /** Runs [block] on the TV; a failed load hands the sound back to the phone, and either way the user is told. */
    internal fun command(
        isLoad: Boolean = false,
        block: Renderer.() -> Unit,
    ) {
        val renderer = mutableActive.value ?: return
        scope.launch {
            withContext(remote) { runCatching { renderer.block() } }.onFailure {
                log.warning("cast: $it")
                val vpn = LocalNetwork.behindVpn && (it is SocketException || it is SocketTimeoutException)
                mutableError.value = "${renderer.name}: ${if (vpn) text(R.string.cast_vpn) else it.message ?: it}"
                if (isLoad && mutableActive.value === renderer) disconnect()
            }
        }
    }

    /** Tells the UI that the last failure was shown. */
    fun errorShown() {
        mutableError.value = null
    }
}

internal fun mime(extension: String): String = MIME_TYPES[extension] ?: "audio/mpeg"

/**
 * Why a TV that got the track [url] is still silent, or null while waiting may still help: it never asked this
 * phone for the track (another network, client isolation, a VPN), or it took enough of it and still does not play.
 */
internal fun silenceReason(
    url: String?,
    bytesServed: Long?,
): String? =
    when {
        url == null -> {
            null
        }

        bytesServed == null -> {
            text(R.string.cast_not_fetched, url.substringBeforeLast('/'))
        }

        bytesServed >= PLAYABLE_BYTES -> {
            text(
                R.string.cast_not_playing,
                bytesServed / BYTES_PER_KB,
                url.substringAfterLast('.'),
            )
        }

        else -> {
            null
        }
    }

/** Why the TV is given up after [failures] status requests in a row went unanswered, the last one [answer]. */
internal fun lostReason(
    answer: Result<*>,
    failures: Int,
) = answer.exceptionOrNull()?.takeIf { failures >= MAX_FAILURES }?.let { it.message ?: "$it" }

/** One TV, though found again as a new object by the next search. */
internal fun isSame(
    one: Renderer?,
    other: Renderer,
) = one != null && one.host == other.host && one.kind == other.kind
