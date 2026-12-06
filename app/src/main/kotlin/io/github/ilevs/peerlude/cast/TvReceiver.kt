package io.github.ilevs.peerlude.cast

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.SocketAddress
import java.util.logging.Logger
import kotlin.concurrent.thread

private const val RECEIVE_TIMEOUT_MS = 500
private const val GONE_NS = 3_000_000_000L
private const val ECHO_EVERY = 20

// Up to this many packets lost in a row are filled with silence; a longer gap is a restart of the stream.
private const val MAX_FILLED = 20

// The queue the TV keeps against Wi-Fi jitter: grows by a step on each gap, shrinks slowly while none comes.
private const val START_TARGET_MS = 30
private const val MIN_TARGET_MS = 10
private const val MAX_TARGET_MS = 200
private const val GROW_MS = 10
private const val SHRINK_MS = 2
private const val SHRINK_EVERY_NS = 5_000_000_000L
private const val MS_PER_S = 1_000
private const val BYTES_PER_SAMPLE = 2

private val log = Logger.getLogger("peerlude")

/** Where the TV plays the phone's sound: an AudioTrack on the device, a fake in tests. */
interface Speaker {
    /** Queues 16-bit PCM; what does not fit now is dropped, never waited for. */
    fun write(
        pcm: ByteArray,
        offset: Int,
        length: Int,
    )

    fun play()

    /** Ms of sound written and not yet taken by the system mixer. */
    fun bufferedMs(): Int

    /** Ms until the last written sample is heard: [bufferedMs] and the device's own output delay. */
    fun untilHeardMs(): Int

    /** How many times the speaker ran dry so far. */
    fun underruns(): Int

    fun release()
}

/**
 * The TV's side of singing through it: plays the PCM a phone's [TvSender] streams, keeping only as much queued as the
 * Wi-Fi's jitter needs, and answers every [ECHO_EVERY]th packet with how long until it is heard, from which the phone
 * measures the delay from its mic to this speaker. [show] holds the track and lyrics while a phone streams.
 */
class TvReceiver(
    private val speakerFor: (sampleRate: Int, channels: Int) -> Speaker,
    private val onStart: () -> Unit,
) {
    private val mutableShow = MutableStateFlow<TvShow?>(null)

    /** The phone's track and lyrics while a phone sings through this TV, otherwise null. */
    val show: StateFlow<TvShow?> = mutableShow.asStateFlow()

    /** The track position heard now. */
    @Volatile
    var positionMs = 0L
        private set

    private var socket: DatagramSocket? = null
    private var speaker: Speaker? = null
    private var format = 0 to 0
    private var isPlaying = false
    private var targetMs = START_TARGET_MS
    private var underruns = 0
    private var calmSince = 0L
    private var heardAt = 0L
    private var dropped = 0
    private var lastSeq = -1
    private var silence = ByteArray(0)

    /** Opens the receiver on any free port, which it returns for the announcement. */
    fun start(): Int {
        val open = DatagramSocket(0).apply { soTimeout = RECEIVE_TIMEOUT_MS }
        socket = open
        thread(name = "tv-receive", isDaemon = true) { receive(open) }
        log.info("tv receiver: listening on port ${open.localPort}")
        return open.localPort
    }

    fun stop() {
        socket?.close()
    }

    private fun receive(socket: DatagramSocket) {
        val data = ByteArray(MAX_DATAGRAM)
        while (!socket.isClosed) {
            val packet = DatagramPacket(data, data.size)
            val isReceived = runCatching { socket.receive(packet) }.isSuccess
            if (isReceived) handle(socket, decode(data, packet.length), packet.socketAddress)
            if (heardAt != 0L && System.nanoTime() - heardAt > GONE_NS) end()
        }
        end()
    }

    private fun handle(
        socket: DatagramSocket,
        message: Any?,
        from: SocketAddress,
    ) {
        val echo =
            when (message) {
                is TvShow -> {
                    if (mutableShow.value == null) {
                        log.info("tv receiver: a phone sings through this TV from $from")
                        onStart()
                    }
                    mutableShow.value = message
                    TvEcho(-1, 0, positionMs)
                }

                is TvAudio -> {
                    play(message)?.takeIf { message.seq % ECHO_EVERY == 0 }
                }

                else -> {
                    null
                }
            } ?: return
        heardAt = System.nanoTime()
        val bytes = encodeEcho(echo)
        runCatching { socket.send(DatagramPacket(bytes, bytes.size, from)) }
    }

    // Plays one packet and returns the answer to it.
    private fun play(audio: TvAudio): TvEcho? {
        if (mutableShow.value == null) return null
        heardAt = System.nanoTime()
        val out = speakerOf(audio)
        // Numbers far back: the phone started its stream again.
        if (audio.seq + MAX_FILLED < lastSeq) lastSeq = audio.seq - 1
        // Lost packets become silence of their length: a loss is no jitter, so it must not grow the queue.
        val lost = audio.seq - lastSeq - 1
        if (isPlaying && lost in 1..MAX_FILLED) {
            if (silence.size < audio.length) silence = ByteArray(audio.length)
            repeat(lost) { out.write(silence, 0, audio.length) }
        }
        val isLate = audio.seq <= lastSeq
        lastSeq = maxOf(lastSeq, audio.seq)
        // Fallen behind (a burst after a Wi-Fi stall) or overtaken by a later packet: this one goes.
        if (isLate || isPlaying && out.bufferedMs() > targetMs + packetMs(audio)) {
            dropped++
        } else {
            out.write(audio.pcm, audio.offset, audio.length)
        }
        if (!isPlaying && out.bufferedMs() >= targetMs) {
            out.play()
            isPlaying = true
            calmSince = System.nanoTime()
        }
        adapt(out)
        val untilHeard = out.untilHeardMs()
        positionMs = audio.positionMs - untilHeard
        return TvEcho(audio.seq, untilHeard, positionMs)
    }

    private fun adapt(out: Speaker) {
        val now = System.nanoTime()
        val runs = out.underruns()
        if (runs > underruns) {
            underruns = runs
            targetMs = (targetMs + GROW_MS).coerceAtMost(MAX_TARGET_MS)
            calmSince = now
            log.info("tv receiver: ran dry, queue now $targetMs ms, $dropped packets dropped so far")
        } else if (now - calmSince > SHRINK_EVERY_NS) {
            targetMs = (targetMs - SHRINK_MS).coerceAtLeast(MIN_TARGET_MS)
            calmSince = now
        }
    }

    private fun speakerOf(audio: TvAudio): Speaker {
        val wanted = audio.sampleRate to audio.channels
        speaker?.takeIf { format == wanted }?.let { return it }
        speaker?.release()
        isPlaying = false
        underruns = 0
        lastSeq = audio.seq - 1
        format = wanted
        return speakerFor(audio.sampleRate, audio.channels).also { speaker = it }
    }

    private fun end() {
        if (mutableShow.value == null) return
        log.info("tv receiver: the phone stopped; $dropped packets dropped, queue $targetMs ms")
        mutableShow.value = null
        heardAt = 0L
        speaker?.release()
        speaker = null
        format = 0 to 0
        isPlaying = false
        lastSeq = -1
    }
}

internal fun packetMs(audio: TvAudio) = audio.length / BYTES_PER_SAMPLE / audio.channels * MS_PER_S / audio.sampleRate
