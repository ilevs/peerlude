package io.github.ilevs.peerlude.cast

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import io.github.ilevs.peerlude.catalog.LyricLine
import io.github.ilevs.peerlude.catalog.Lyrics
import kotlinx.coroutines.flow.StateFlow
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.logging.Logger

// A modest picture keeps the phone's encoder cheap; lyrics need no more. The encoder makes a key frame every 2 s,
// where the HLS segments are cut.
private const val WIDTH = 1280
private const val HEIGHT = 720
private const val FPS = 10
private const val VIDEO_BITRATE = 1_500_000
private const val AUDIO_BITRATE = 128_000

// One-second segments: a receiver plays about three segments behind the live edge, so the voice slider and a
// pause are heard that much later on the TV (2 s segments with a 4 s target duration put the Haier ~12 s behind).
private const val KEY_INTERVAL_S = 1
private const val SEGMENT_US = 1_000_000L

// 30 s of segments: a TV that plays far behind the live edge still finds the one it asks for. Six of 2 s, as many
// seconds as the Haier lagged, ran out under it and the track cut out every 5-15 s (ilia, 2026-12-05).
private const val SEGMENTS_KEPT = 30
private const val US_PER_S = 1_000_000L
private const val MS_PER_S = 1_000L
private const val MS_PER_MINUTE = 60_000L
private const val SECONDS_PER_MINUTE = 60L
private const val BAR_HEIGHT = 8f
private const val SILENCE_SLACK_MS = 500L
private const val NS_PER_MS = 1_000_000L
private const val PCM_QUEUE = 256
private const val CLIENT_QUEUE = 4_096
private const val POLL_MS = 20L
private const val DEQUEUE_US = 10_000L
private const val PERCENT = 100

// The encoder stops this long after the last request: the TV went away.
private const val IDLE_MS = 20_000L
private const val FIRST_SEGMENT_MS = 10_000L
private const val REPORT_MS = 10_000L

// The decoded audio reaches the encoder this much before the phone's own position: the sink's buffer.
// shortcut: a fixed guess of DefaultAudioSink's buffer; measure the sink's latency if lyrics run late on some TV.
private const val SINK_LEAD_MS = 250L

private val log = Logger.getLogger("peerlude")

/**
 * The karaoke for [CastController]: the [video], whether karaoke [isOn], and a track's artist and lyrics (null when
 * there are none; throws when they could not be fetched).
 */
class KaraokeCast(
    val video: KaraokeVideo,
    val isOn: StateFlow<Boolean>,
    val lyrics: suspend (MediaItem) -> Pair<String, Lyrics?>,
) {
    /** The TV's picture of [item] with its lyrics; null when they could not be fetched, to be tried again. */
    suspend fun scene(
        item: MediaItem,
        title: String,
    ): Scene? {
        val found = runCatching { lyrics(item) }
        log.info("TV video lyrics «$title»: ${found.map { (_, it) -> it?.lines?.size ?: "none" }}")
        val (artist, words) = found.getOrNull() ?: return null
        return Scene(title, artist, words?.lines, words?.synced ?: true)
    }
}

/** What the TV shows: the track, its lyrics (null while unknown) and where the phone is in it. */
data class Scene(
    val title: String = "",
    val artist: String = "",
    val lines: List<LyricLine>? = null,
    val synced: Boolean = true,
    val positionMs: Long = 0,
    val atMs: Long = 0,
    val isPlaying: Boolean = false,
    val durationMs: Long = 0,
)

/**
 * The karaoke for a TV, as live video the phone renders: the lyrics drawn over a plain background, with the audio the
 * phone's player makes (the karaoke mix, as this sink sits after the karaoke processor). Encoded by the phone's own
 * H.264 and AAC encoders into an MPEG transport stream, served whole to DLNA TVs and as HLS to Chromecast and Roku,
 * which all play it without an app of ours. Runs only while a TV fetches it.
 */
@OptIn(UnstableApi::class) // AudioBufferSink, the way to see the audio the player plays
class KaraokeVideo : TeeAudioProcessor.AudioBufferSink {
    @Volatile
    var scene = Scene()

    // Unguessable paths: the stream is the phone's own audio, on the local network.
    private val token = UUID.randomUUID().toString()
    val tsPath = "/karaoke-$token.ts"
    val hlsPath = "/karaoke-$token.m3u8"
    private val segmentPrefix = "/karaoke-$token-"

    private val lock = Object()
    private var format: Triple<Int, Int, Int>? = null
    private var encoder: Encoder? = null
    private var hasFailed = false

    @Volatile
    private var requestedAt = 0L
    private val clients = CopyOnWriteArrayList<ArrayBlockingQueue<ByteArray>>()
    private val segments = ArrayDeque<Pair<Int, ByteArray>>()
    private val segmentDurations = ArrayDeque<Long>()
    private var segmentNumber = 0
    private var current = ByteArrayOutputStream()
    private var currentStartUs = 0L

    override fun flush(
        sampleRateHz: Int,
        channelCount: Int,
        encoding: Int,
    ) {
        synchronized(lock) {
            val next = Triple(sampleRateHz, channelCount, encoding)
            if (next == format) return
            format = next
            hasFailed = false
            encoder?.stop()
            encoder = null
        }
    }

    override fun handleBuffer(buffer: ByteBuffer) {
        val encoder = synchronized(lock) { encoder ?: startIfWanted() } ?: return
        val bytes = ByteArray(buffer.remaining())
        buffer.duplicate().get(bytes)
        encoder.offer(bytes)
    }

    /** Serves [path] if it is one of the karaoke stream's; false for other paths. Blocks while a TV watches. */
    fun serve(
        path: String,
        out: OutputStream,
    ): Boolean {
        val isOurs = path == tsPath || path == hlsPath || path.startsWith(segmentPrefix)
        if (isOurs) requestedAt = SystemClock.elapsedRealtime()
        val number = path.removePrefix(segmentPrefix).removeSuffix(".ts").toIntOrNull()
        val segment = synchronized(lock) { segments.firstOrNull { it.first == number }?.second }
        when {
            path == tsPath -> {
                streamTs(out)
            }

            path == hlsPath -> {
                respond(out, "application/vnd.apple.mpegurl", awaitPlaylist().toByteArray())
            }

            path.startsWith(segmentPrefix) && segment != null -> {
                respond(out, "video/mp2t", segment)
            }

            else -> {
                if (number != null) log.warning { "karaoke video: segment $number asked for, no longer kept" }
                return false
            }
        }
        return true
    }

    private fun streamTs(out: OutputStream) {
        val queue = ArrayBlockingQueue<ByteArray>(CLIENT_QUEUE)
        clients += queue
        try {
            val head =
                "HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\n$DLNA_LIVE_HEADERS$CORS_HEADERS" +
                    "Connection: close\r\n\r\n"
            out.write(head.toByteArray(Charsets.ISO_8859_1))
            while (true) {
                requestedAt = SystemClock.elapsedRealtime()
                val packet = queue.poll(1, TimeUnit.SECONDS) ?: continue
                out.write(packet)
            }
        } catch (_: IOException) {
            // The TV hung up.
        } finally {
            clients -= queue
        }
    }

    private fun respond(
        out: OutputStream,
        mime: String,
        body: ByteArray,
    ) {
        val head =
            "HTTP/1.1 200 OK\r\nContent-Type: $mime\r\nContent-Length: ${body.size}\r\n$CORS_HEADERS" +
                "Connection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }

    // A TV asks for the playlist before the encoder runs: it waits for the first segment rather than give up.
    private fun awaitPlaylist(): String {
        val deadline = SystemClock.elapsedRealtime() + FIRST_SEGMENT_MS
        while (synchronized(lock) { segments.isEmpty() } && SystemClock.elapsedRealtime() < deadline) {
            requestedAt = SystemClock.elapsedRealtime()
            Thread.sleep(POLL_MS)
        }
        return playlist()
    }

    private fun playlist(): String =
        synchronized(lock) {
            livePlaylist(segmentPrefix.removePrefix("/"), segments.map { it.first }.zip(segmentDurations))
        }

    // Under the lock: starts the encoder once a TV asked for the stream recently and the audio format is known.
    // A failed start is not retried until the format changes, so the playback thread never spins on it.
    private fun startIfWanted(): Encoder? {
        val isWanted = !hasFailed && SystemClock.elapsedRealtime() - requestedAt < IDLE_MS
        val (rate, channels, encoding) = format?.takeIf { isWanted } ?: return null
        val started = if (encoding == C.ENCODING_PCM_16BIT) Encoder(rate, channels) else null
        hasFailed = started == null
        if (started == null) log.warning { "karaoke video: no encoder for audio encoding $encoding" }
        encoder = started
        return started
    }

    // Packets of the stream: to each TV on the whole stream, and into the HLS segment being made.
    private fun onPacket(packet: ByteArray) {
        clients.forEach { it.offer(packet) }
        synchronized(lock) { current.write(packet) }
    }

    // A key frame at [ptsUs] begins: the segment so far closes if it is long enough.
    internal fun onKeyFrame(ptsUs: Long) =
        synchronized(lock) {
            if (current.size() == 0 || ptsUs - currentStartUs < SEGMENT_US) {
                if (current.size() == 0) currentStartUs = ptsUs
                return@synchronized
            }
            segments.addLast(segmentNumber++ to current.toByteArray())
            segmentDurations.addLast(ptsUs - currentStartUs)
            if (segments.size > SEGMENTS_KEPT) {
                segments.removeFirst()
                segmentDurations.removeFirst()
            }
            current = ByteArrayOutputStream()
            currentStartUs = ptsUs
        }

    private inner class Encoder(
        private val sampleRate: Int,
        private val channels: Int,
    ) {
        private val pcm = ArrayBlockingQueue<ByteArray>(PCM_QUEUE)
        private lateinit var audio: MediaCodec
        private lateinit var video: MediaCodec
        private lateinit var surface: Surface
        private val muxer = TsMuxer(::onPacket)
        private val painter = Painter()
        private val videoTimes = ArrayDeque<Long>()
        private var config = ByteArray(0)
        private var frames = 0L
        private var nextVideoUs = 0L
        private var clockStartMs = 0L

        @Volatile
        private var isRunning = true

        init {
            Thread(::run, "karaoke-video").apply { isDaemon = true }.start()
        }

        // On the encoder's own thread: opening codecs can take a while, and the playback thread must never wait.
        private fun open() {
            log.info { "karaoke video: opening the encoders for $sampleRate Hz, $channels channels" }
            audio = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            video = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            audio.configure(
                MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)
                },
                null,
                null,
                MediaCodec.CONFIGURE_FLAG_ENCODE,
            )
            video.configure(
                MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, WIDTH, HEIGHT).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, VIDEO_BITRATE)
                    setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEY_INTERVAL_S)
                },
                null,
                null,
                MediaCodec.CONFIGURE_FLAG_ENCODE,
            )
            surface = video.createInputSurface()
            audio.start()
            video.start()
            log.info { "karaoke video: ${video.name} ${WIDTH}x$HEIGHT $FPS fps, ${audio.name}" }
        }

        fun offer(bytes: ByteArray) {
            pcm.offer(bytes)
        }

        fun stop() {
            isRunning = false
        }

        // Not retried until the audio format changes.
        private fun fail(e: Exception) {
            log.warning { "karaoke video stopped: $e" }
            synchronized(lock) { hasFailed = true }
        }

        private fun run() {
            val startedMs = SystemClock.elapsedRealtime()
            var reportedMs = startedMs
            var cpuNs = Debug.threadCpuTimeNanos()
            try {
                open()
                while (isRunning && SystemClock.elapsedRealtime() - requestedAt < IDLE_MS) {
                    val bytes = pcm.poll(POLL_MS, TimeUnit.MILLISECONDS)
                    if (bytes != null && clockStartMs == 0L) clockStartMs = SystemClock.elapsedRealtime()
                    if (bytes != null) encodeAudio(bytes) else fillSilence()
                    drainAudio()
                    drainVideo()
                    val now = SystemClock.elapsedRealtime()
                    if (now - reportedMs >= REPORT_MS) {
                        val cpu = Debug.threadCpuTimeNanos()
                        val percent = (cpu - cpuNs) / NS_PER_MS * PERCENT / (now - reportedMs)
                        log.info { "karaoke video: encoder thread cpu $percent %, ${nextVideoUs / US_PER_S} s out" }
                        reportedMs = now
                        cpuNs = cpu
                    }
                }
            } catch (e: IOException) {
                fail(e)
            } catch (e: IllegalStateException) {
                fail(e)
            } catch (e: IllegalArgumentException) {
                fail(e)
            } finally {
                synchronized(lock) { if (encoder == this) encoder = null }
                runCatching { audio.release() }
                runCatching { video.release() }
                runCatching { surface.release() }
            }
        }

        // A live stream that runs short of real time stalls the TV (its spinner mid-track): while the phone's player
        // waits for data or is paused, silence keeps the stream going at the wall clock's pace.
        private fun fillSilence() {
            if (clockStartMs == 0L) return
            val mediaMs = frames * MS_PER_S / sampleRate
            val behindMs = SystemClock.elapsedRealtime() - clockStartMs - mediaMs - SILENCE_SLACK_MS
            if (behindMs > 0) encodeAudio(ByteArray((behindMs * sampleRate / MS_PER_S).toInt() * 2 * channels))
        }

        private fun encodeAudio(bytes: ByteArray) {
            var offset = 0
            while (offset < bytes.size) {
                val index = audio.dequeueInputBuffer(DEQUEUE_US)
                if (index < 0) {
                    drainAudio()
                    continue
                }
                val input = requireNotNull(audio.getInputBuffer(index))
                val n = minOf(input.remaining(), bytes.size - offset)
                input.put(bytes, offset, n)
                val ptsUs = frames * US_PER_S / sampleRate
                audio.queueInputBuffer(index, 0, n, ptsUs, 0)
                offset += n
                frames += n / (2 * channels)
            }
            // The audio is the clock: a frame of lyrics for each 1/FPS of it.
            while (frames * US_PER_S / sampleRate >= nextVideoUs) {
                // Software encoders (the emulator's) ignore the key frame interval; the HLS segments need them.
                if (nextVideoUs % (KEY_INTERVAL_S * US_PER_S) == 0L) {
                    video.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
                }
                val canvas = surface.lockHardwareCanvas()
                painter.draw(canvas, scene)
                surface.unlockCanvasAndPost(canvas)
                videoTimes.addLast(nextVideoUs)
                nextVideoUs += US_PER_S / FPS
            }
        }

        private fun drainAudio() {
            val info = MediaCodec.BufferInfo()
            while (true) {
                val index = audio.dequeueOutputBuffer(info, 0)
                if (index < 0) return
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                    val output = requireNotNull(audio.getOutputBuffer(index))
                    val frame = ByteArray(ADTS_HEADER + info.size)
                    adtsHeader(frame, sampleRate, channels)
                    output.position(info.offset)
                    output.get(frame, ADTS_HEADER, info.size)
                    muxer.audio(frame, info.presentationTimeUs)
                }
                audio.releaseOutputBuffer(index, false)
            }
        }

        private fun drainVideo() {
            val info = MediaCodec.BufferInfo()
            while (true) {
                val index = video.dequeueOutputBuffer(info, 0)
                if (index < 0) return
                val output = requireNotNull(video.getOutputBuffer(index))
                val data = ByteArray(info.size)
                output.position(info.offset)
                output.get(data)
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                    config = data
                } else if (info.size > 0) {
                    // Frames come out in the order they were drawn; the surface's own times are the wall clock's.
                    val ptsUs = videoTimes.removeFirstOrNull() ?: nextVideoUs
                    val isKey = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                    if (isKey) onKeyFrame(ptsUs)
                    muxer.video(if (isKey) config + data else data, ptsUs, isKey)
                }
                video.releaseOutputBuffer(index, false)
            }
        }
    }
}

/** The HLS playlist of the [segments] kept (number, duration in µs), named [prefix]<number>.ts. */
internal fun livePlaylist(
    prefix: String,
    segments: List<Pair<Int, Long>>,
): String {
    // No segment may be longer than the target duration rounded; a receiver waits that long between reloads.
    val target = maxOf(1L, segments.maxOfOrNull { (_, us) -> (us + US_PER_S / 2) / US_PER_S } ?: 1L)
    return buildString {
        append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:$target\n")
        append("#EXT-X-MEDIA-SEQUENCE:${segments.firstOrNull()?.first ?: 0}\n")
        segments.forEach { (number, us) ->
            append("#EXTINF:%.3f,\n".format(Locale.ROOT, us.toDouble() / US_PER_S))
            append("$prefix$number.ts\n")
        }
    }
}

internal fun clock(ms: Long) = "%d:%02d".format(Locale.ROOT, ms / MS_PER_MINUTE, ms / MS_PER_S % SECONDS_PER_MINUTE)

// Draws one frame: the track at the top, the line being sung big in the middle, the lines around it dim.
private class Painter {
    private val background = Color.rgb(16, 16, 28)
    private val small = paint(36f, Color.rgb(170, 170, 190), bold = false, centred = false)
    private val dim = paint(48f, Color.rgb(140, 140, 160), bold = false, centred = true)
    private val lit = paint(72f, Color.WHITE, bold = true, centred = true)
    private val margin = 64f
    private val titleY = 80f
    private val middle = HEIGHT / 2f + 24f
    private val previousY = middle - 120f
    private val nextY = middle + 110f
    private val afterNextY = middle + 190f
    private val barY = HEIGHT - 110f
    private val timeY = HEIGHT - 56f
    private val barTrack = Paint().apply { color = Color.rgb(60, 60, 84) }
    private val barPlayed = Paint().apply { color = Color.rgb(150, 124, 255) }

    fun draw(
        canvas: Canvas,
        scene: Scene,
    ) {
        canvas.drawColor(background)
        val track = listOf(scene.artist, scene.title).filter { it.isNotBlank() }.joinToString(" — ")
        canvas.drawText(track, margin, titleY, small)
        val lines = scene.lines.orEmpty()
        val elapsed = if (scene.isPlaying) SystemClock.elapsedRealtime() - scene.atMs else 0
        val at = lineAt(lines, scene.synced, scene.positionMs + elapsed + SINK_LEAD_MS, scene.durationMs)
        lines.getOrNull(at - 1)?.let { fit(canvas, it.text, previousY, dim) }
        fit(canvas, lines.getOrNull(at)?.text?.ifEmpty { null } ?: "♪", middle, lit)
        lines.getOrNull(at + 1)?.let { fit(canvas, it.text, nextY, dim) }
        lines.getOrNull(at + 2)?.let { fit(canvas, it.text, afterNextY, dim) }
        // The track's own time: the receiver's bar only says LIVE and counts from the start of the cast.
        if (scene.durationMs > 0) {
            val played = (scene.positionMs + elapsed).coerceIn(0, scene.durationMs)
            val end = WIDTH - margin
            canvas.drawRect(margin, barY, end, barY + BAR_HEIGHT, barTrack)
            canvas.drawRect(
                margin,
                barY,
                margin + (end - margin) * played / scene.durationMs,
                barY + BAR_HEIGHT,
                barPlayed,
            )
            canvas.drawText("${clock(played)} / ${clock(scene.durationMs)}", margin, timeY, small)
        }
    }

    // Centred, shrunk to the picture's width if it is wider.
    private fun fit(
        canvas: Canvas,
        text: String,
        y: Float,
        paint: Paint,
    ) {
        val size = paint.textSize
        val room = WIDTH - 2 * margin
        val width = paint.measureText(text)
        if (width > room) paint.textSize = size * room / width
        canvas.drawText(text, WIDTH / 2f, y, paint)
        paint.textSize = size
    }

    private fun paint(
        size: Float,
        color: Int,
        bold: Boolean,
        centred: Boolean,
    ) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = size
        this.color = color
        typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        textAlign = if (centred) Paint.Align.CENTER else Paint.Align.LEFT
    }
}

// A live stream has no length or byte ranges; these flags say so to DLNA TVs.
private const val DLNA_LIVE_HEADERS =
    "transferMode.dlna.org: Streaming\r\n" +
        "contentFeatures.dlna.org: DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n"

/**
 * The line sung at [positionMs]: by its time in [synced] lyrics; in lyrics without times, the line as far into
 * them as the position is into the track's [durationMs], so the TV still shows the words roughly where they are.
 */
internal fun lineAt(
    lines: List<LyricLine>,
    synced: Boolean,
    positionMs: Long,
    durationMs: Long,
): Int =
    when {
        synced -> lines.indexOfLast { it.timeMs <= positionMs }
        durationMs <= 0 || lines.isEmpty() -> -1
        else -> (lines.size * positionMs / durationMs).toInt().coerceIn(0, lines.size - 1)
    }
