package io.github.ilevs.peerlude.cast

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import io.github.ilevs.peerlude.R
import io.github.ilevs.peerlude.text
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import java.util.logging.Logger
import kotlin.concurrent.thread

private const val PACKETS_PER_S = 200
private const val QUEUE_PACKETS = 400
private const val POLL_MS = 20L
private const val SCENE_EVERY_NS = 500_000_000L

// After a pause or a stall the clock starts again, rather than sending the backlog at once.
private const val LATE_NS = 50_000_000L
private const val ANSWER_TIMEOUT_MS = 200
private const val ALIVE_NS = 3_000_000_000L
private const val SAMPLES = 64
private const val REPORT_NS = 10_000_000_000L
private const val NS_PER_MS = 1_000_000L
private const val NS_PER_S = 1_000_000_000L
private const val MS_PER_S = 1_000L
private const val BYTES_PER_SAMPLE = 2
private const val HALF = 2

// The player's sink holds this much decoded audio ahead of what the phone plays: see KaraokeVideo.
private const val SINK_LEAD_MS = 250L

private val log = Logger.getLogger("peerlude")

/** The phone's microphone as [TvSender] reads it. */
interface Mic {
    /**
     * Fills [into] with the freshest [frames] mono samples at [sampleRate] (silence where it has none yet) and tells
     * how many ns ago the first was captured, or null while the mic is off.
     */
    fun take(
        into: ShortArray,
        frames: Int,
        sampleRate: Int,
    ): Long?

    /** Stops recording, as the TV is gone. */
    fun close()
}

/** Delay from the phone's mic to the TV's speaker and its parts, in ms; [mic] is 0 while the mic is off. */
data class TvDelay(
    val total: Int,
    val mic: Int,
    val network: Int,
    val tv: Int,
)

/**
 * The phone's side of singing through a TV that runs Peerlude: the sound the player makes (the karaoke mix, as this
 * sink sits after the karaoke processor) with the phone's [mic] mixed in, sent to the TV as plain PCM over UDP in
 * 5 ms packets. The packets leave in real time, so the TV keeps only a few queued, and the mic is mixed in as each
 * one leaves: the voice reaches the TV in tens of ms, where the Cast video lags seconds behind. The TV answers some
 * packets; from those comes [delay].
 */
@OptIn(UnstableApi::class) // AudioBufferSink, the way to see the audio the player plays
class TvSender(
    private val scene: () -> Scene,
    private val mic: Mic,
    private val clockMs: () -> Long,
) : TeeAudioProcessor.AudioBufferSink {
    private class Chunk(
        val pcm: ByteArray,
        val sampleRate: Int,
        val channels: Int,
        val positionMs: Long,
    )

    @Volatile
    private var target: InetSocketAddress? = null

    @Volatile
    private var socket: DatagramSocket? = null
    private val queue = ArrayBlockingQueue<Chunk>(QUEUE_PACKETS)
    private var sampleRate = 0
    private var channels = 0
    private var isPcm16 = false

    // When each recent packet left and how old its mic sound was, by sequence number.
    private val sentAt = LongArray(SAMPLES)
    private val micAge = LongArray(SAMPLES)
    private val delays = ArrayDeque<TvDelay>()

    @Volatile
    private var answeredAt = 0L

    @Volatile
    private var heardMs = 0L
    private var reportedAt = 0L
    private val mutableDelay = MutableStateFlow<TvDelay?>(null)

    /** The latest median delay from the mic (or the player, with the mic off) to the TV's speaker. */
    val delay: StateFlow<TvDelay?> = mutableDelay.asStateFlow()

    override fun flush(
        sampleRateHz: Int,
        channelCount: Int,
        encoding: Int,
    ) {
        sampleRate = sampleRateHz
        channels = channelCount
        isPcm16 = encoding == C.ENCODING_PCM_16BIT
        // A seek or another track: the TV hears the new sound now, not after the old backlog.
        queue.clear()
    }

    override fun handleBuffer(buffer: ByteBuffer) {
        if (target == null || !isPcm16 || channels !in 1..2) return
        val chunkBytes = sampleRate / PACKETS_PER_S * channels * BYTES_PER_SAMPLE
        val scene = scene()
        val elapsed = if (scene.isPlaying) clockMs() - scene.atMs else 0
        val startMs = scene.positionMs + elapsed + SINK_LEAD_MS
        val data = buffer.duplicate()
        var index = 0
        while (data.hasRemaining()) {
            val pcm = ByteArray(minOf(chunkBytes, data.remaining()))
            data.get(pcm)
            val chunk = Chunk(pcm, sampleRate, channels, startMs + index * MS_PER_S / PACKETS_PER_S)
            // Two seconds behind: the TV would only fall further back, so it hears from here.
            if (!queue.offer(chunk)) {
                queue.clear()
                queue.offer(chunk)
            }
            index++
        }
    }

    /** Starts sending to the TV at [address]; a second call for the same TV changes nothing. */
    @Synchronized
    fun start(address: InetSocketAddress) {
        if (address == target && socket != null) return
        stop()
        val open = DatagramSocket().apply { soTimeout = ANSWER_TIMEOUT_MS }
        LocalNetwork.bind(open)
        socket = open
        target = address
        answeredAt = System.nanoTime()
        thread(name = "tv-send", isDaemon = true) { send(open, address) }
        thread(name = "tv-answers", isDaemon = true) { listen(open) }
        log.info("tv link: sending to $address")
    }

    @Synchronized
    fun stop() {
        target = null
        socket?.close()
        socket = null
        queue.clear()
        delays.clear()
        mutableDelay.value = null
        mic.close()
    }

    /** The track position the TV plays now, or null when it has not answered for a while. */
    fun heardPositionMs(): Long? = heardMs.takeIf { System.nanoTime() - answeredAt < ALIVE_NS }

    private fun send(
        socket: DatagramSocket,
        address: InetSocketAddress,
    ) {
        var seq = 0
        var due = 0L
        var sceneAt = 0L
        var voice = ShortArray(0)
        while (!socket.isClosed) {
            val now = System.nanoTime()
            if (now - sceneAt > SCENE_EVERY_NS) {
                sceneAt = now
                // Also the heartbeat: the TV answers it while the player is paused.
                val scene = scene()
                runCatching {
                    socket.send(
                        packet(
                            encodeShow(TvShow(scene.title, scene.artist, scene.lines.takeIf { scene.synced })),
                            address,
                        ),
                    )
                }
            }
            val chunk = queue.poll(POLL_MS, TimeUnit.MILLISECONDS) ?: continue
            if (due == 0L || System.nanoTime() - due > LATE_NS) due = System.nanoTime()
            LockSupport.parkNanos(due - System.nanoTime())
            val frames = chunk.pcm.size / BYTES_PER_SAMPLE / chunk.channels
            if (voice.size < frames) voice = ShortArray(frames)
            val age = mic.take(voice, frames, chunk.sampleRate)
            if (age != null) mix(chunk.pcm, chunk.channels, voice, frames)
            val slot = seq % SAMPLES
            micAge[slot] = age ?: 0L
            sentAt[slot] = System.nanoTime()
            val audio = TvAudio(seq, chunk.sampleRate, chunk.channels, chunk.positionMs, chunk.pcm)
            runCatching { socket.send(packet(encodeAudio(audio), address)) }
            seq++
            due += frames * NS_PER_S / chunk.sampleRate
        }
    }

    private fun listen(socket: DatagramSocket) {
        val data = ByteArray(MAX_DATAGRAM)
        while (!socket.isClosed) {
            val packet = DatagramPacket(data, data.size)
            // A timeout lets the loop see the socket closed; closing it ends the wait too.
            val isReceived = runCatching { socket.receive(packet) }.isSuccess
            if (isReceived) (decode(data, packet.length) as? TvEcho)?.let(::answered)
        }
    }

    private fun answered(echo: TvEcho) {
        val now = System.nanoTime()
        answeredAt = now
        heardMs = echo.positionMs
        // The heartbeat's answer says the TV is there; only the audio's carries a delay.
        if (echo.seq < 0) return
        val slot = echo.seq % SAMPLES
        val network = ((now - sentAt[slot]) / HALF / NS_PER_MS).toInt()
        val micMs = (micAge[slot] / NS_PER_MS).toInt()
        record(TvDelay(micMs + network + echo.holdMs, micMs, network, echo.holdMs))
        if (now - reportedAt < REPORT_NS) return
        reportedAt = now
        mutableDelay.value?.let {
            log.info(
                String.format(
                    Locale.ROOT,
                    "tv link: mic_to_tv_ms=%d (mic %d, network %d, tv %d)",
                    it.total,
                    it.mic,
                    it.network,
                    it.tv,
                ),
            )
        }
    }

    @Synchronized
    private fun record(sample: TvDelay) {
        delays.addLast(sample)
        if (delays.size > SAMPLES) delays.removeFirst()
        mutableDelay.value = delays.sortedBy { it.total }[delays.size / HALF]
    }
}

internal fun packet(
    bytes: ByteArray,
    address: InetSocketAddress,
) = DatagramPacket(bytes, bytes.size, address)

/** Adds the mono [voice] to every channel of the little-endian 16-bit [pcm], clipped. */
internal fun mix(
    pcm: ByteArray,
    channels: Int,
    voice: ShortArray,
    frames: Int,
) {
    val samples = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    for (frame in 0 until frames) {
        for (channel in 0 until channels) {
            val at = frame * channels + channel
            val sum = samples.get(at) + voice[frame]
            samples.put(at, sum.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
        }
    }
}

/**
 * A TV running Peerlude: it plays what [sender] streams, so it follows the phone's player with no commands of its own
 * and the voice from the phone's mic comes out of it in tens of ms.
 */
class PeerludeTv(
    override val name: String,
    override val host: String,
    private val port: Int,
    private val sender: TvSender,
) : Renderer {
    override val kind = "Peerlude"

    override fun load(
        media: CastMedia,
        positionMs: Long,
    ) = sender.start(InetSocketAddress(host, port))

    // The phone's own pauses and seeks reach the TV as the sound it streams.
    override fun play() = Unit

    override fun pause() = Unit

    override fun seek(positionMs: Long) = Unit

    override fun positionMs(): Long = sender.heardPositionMs() ?: throw IOException(text(R.string.tv_no_answer, name))

    override fun close() = sender.stop()
}
