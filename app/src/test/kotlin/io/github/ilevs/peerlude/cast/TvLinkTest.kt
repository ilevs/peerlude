package io.github.ilevs.peerlude.cast

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import io.github.ilevs.peerlude.catalog.LyricLine
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

private const val RATE = 44_100
private const val CHANNELS = 2
private const val BURST_MS = 100L
private const val HAL_MS = 10
private const val MIC_AGE_NS = 5_000_000L
private const val NS_PER_S = 1_000_000_000L
private const val MS_PER_S = 1_000L

/** A speaker that plays in real time: it runs dry when the packets come late, as an AudioTrack does. */
private class FakeSpeaker(
    private val rate: Int,
) : Speaker {
    var written = 0L
    private var head = 0L
    private var tickedAt = 0L
    private var runs = 0
    private var isDry = false

    @Synchronized
    private fun tick() {
        if (tickedAt == 0L) return
        val now = System.nanoTime()
        head += (now - tickedAt) * rate / NS_PER_S
        tickedAt = now
        if (head > written) {
            if (!isDry) runs++
            isDry = true
            head = written
        } else {
            isDry = false
        }
    }

    @Synchronized
    override fun write(
        pcm: ByteArray,
        offset: Int,
        length: Int,
    ) {
        tick()
        written += length / (CHANNELS * 2)
    }

    @Synchronized
    override fun play() {
        tickedAt = System.nanoTime()
    }

    @Synchronized
    override fun bufferedMs(): Int {
        tick()
        return ((written - head) * MS_PER_S / rate).toInt()
    }

    override fun untilHeardMs() = bufferedMs() + HAL_MS

    override fun underruns() = runs

    override fun release() = Unit
}

/** Between the phone and the TV: drops every [dropEvery]th packet and, while [isStalled], holds them all back. */
private class FlakyWifi(
    private val tv: SocketAddress,
) {
    val socket = DatagramSocket()

    @Volatile
    var dropEvery = 0

    @Volatile
    var isStalled = false
    private val held = mutableListOf<ByteArray>()

    init {
        thread(isDaemon = true) {
            var phone: SocketAddress? = null
            var count = 0
            val data = ByteArray(MAX_DATAGRAM)
            while (!socket.isClosed) {
                val packet = DatagramPacket(data, data.size)
                if (runCatching { socket.receive(packet) }.isFailure) break
                val bytes = data.copyOf(packet.length)
                if (packet.socketAddress == tv) {
                    phone?.let { socket.send(DatagramPacket(bytes, bytes.size, it)) }
                } else {
                    phone = packet.socketAddress
                    count++
                    if (dropEvery == 0 || count % dropEvery != 0) toTv(bytes)
                }
            }
        }
    }

    private fun toTv(bytes: ByteArray) {
        held += bytes
        if (isStalled) return
        held.forEach { socket.send(DatagramPacket(it, it.size, tv)) }
        held.clear()
    }
}

/**
 * The stream from the phone to a TV running Peerlude over real UDP on this machine, with the player's bursts, a
 * flaky Wi-Fi (lost packets, a stall and the burst after it), the phone going away and another sample rate. The TV
 * must keep playing, stay near live and measure the delay from the mic to its speaker.
 */
@OptIn(UnstableApi::class) // TvSender is the player's audio sink
class TvLinkTest {
    private val speakers = mutableListOf<FakeSpeaker>()
    private var started = false
    private val receiver = TvReceiver({ rate, _ -> FakeSpeaker(rate).also { speakers += it } }) { started = true }
    private val port = receiver.start()
    private val wifi = FlakyWifi(InetSocketAddress("127.0.0.1", port))
    private val micOn =
        object : Mic {
            override fun take(
                into: ShortArray,
                frames: Int,
                sampleRate: Int,
            ): Long {
                into.fill(0, 0, frames)
                return MIC_AGE_NS
            }

            override fun close() = Unit
        }
    private val scene = Scene(title = "Time", artist = "Pink Floyd", lines = listOf(LyricLine(0, "Ticking away")))
    private val sender = TvSender({ scene }, micOn) { 0L }

    @After
    fun stop() {
        sender.stop()
        receiver.stop()
        wifi.socket.close()
    }

    // The player's sink hands its audio over in bursts, as DefaultAudioSink does.
    private fun play(
        ms: Long,
        rate: Int = RATE,
    ) {
        val burst = ByteBuffer.allocate((rate * BURST_MS / MS_PER_S).toInt() * CHANNELS * 2)
        repeat((ms / BURST_MS).toInt()) {
            sender.handleBuffer(burst.duplicate())
            Thread.sleep(BURST_MS)
        }
    }

    @Test
    fun theTvPlaysNearLiveThroughAFlakyWifi() {
        sender.flush(RATE, CHANNELS, C.ENCODING_PCM_16BIT)
        sender.start(InetSocketAddress("127.0.0.1", wifi.socket.localPort))
        play(2_000)
        assertTrue("the TV showed no track", started)
        assertEquals("Time", receiver.show.value?.title)
        val calm = checkNotNull(sender.delay.value) { "no delay measured" }
        println("METRIC tv_link_mic_to_tv_ms=${calm.total}")
        println("METRIC tv_link_tv_queue_ms=${calm.tv - HAL_MS}")
        assertTrue("a calm link took ${calm.total} ms", calm.total < 120)

        // Every tenth packet lost, then the Wi-Fi stalls for 300 ms and lets the backlog through at once.
        wifi.dropEvery = 10
        play(1_000)
        // Lost packets are filled with silence: they must not grow the TV's queue as jitter does.
        val lossy = checkNotNull(sender.delay.value) { "no delay measured with losses" }
        println("METRIC tv_link_with_losses_ms=${lossy.total}")
        assertTrue("10 % lost packets put the TV ${lossy.total} ms behind", lossy.total < 120)
        wifi.isStalled = true
        play(300)
        wifi.isStalled = false
        wifi.dropEvery = 0
        play(1_500)
        val after = checkNotNull(sender.delay.value) { "no delay measured after the stall" }
        println("METRIC tv_link_after_stall_ms=${after.total}")
        assertTrue("the TV stayed ${after.total} ms behind after a stall", after.total < 300)
        assertTrue("the TV heard nothing", speakers.single().written > RATE * 3)
        assertNotNull(sender.heardPositionMs())

        // Another track at another rate: a new speaker.
        sender.flush(48_000, CHANNELS, C.ENCODING_PCM_16BIT)
        play(500, 48_000)
        assertEquals(2, speakers.size)

        // The phone goes away: the TV's screen goes back to the app.
        sender.stop()
        Thread.sleep(4_000)
        assertNull(receiver.show.value)
        assertNull(sender.delay.value)
    }

    @Test
    fun theVoiceIsMixedIntoEveryChannelClipped() {
        val pcm = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        pcm.asShortBuffer().put(shortArrayOf(100, -100, 32_000, -32_000))
        val bytes = pcm.array()
        mix(bytes, 2, shortArrayOf(50, 1_000), 2)
        val out = ShortArray(4)
        ByteBuffer
            .wrap(bytes)
            .order(ByteOrder.LITTLE_ENDIAN)
            .asShortBuffer()
            .get(out)
        assertArrayEquals(shortArrayOf(150, -50, Short.MAX_VALUE, -31_000), out)
    }

    @Test
    fun datagramsSurviveTheTrip() {
        val audio = encodeAudio(TvAudio(7, RATE, 2, 1_234, byteArrayOf(1, 2, 3, 4)))
        val decoded = decode(audio, audio.size) as TvAudio
        assertEquals(1_234, decoded.positionMs)
        assertEquals(4, decoded.length)
        val show = TvShow("Время", "Кино", listOf(LyricLine(1_500, "Тик-так")))
        val bytes = encodeShow(show)
        assertEquals(show, decode(bytes, bytes.size))
        val echo = TvEcho(3, 42, 9_000)
        val echoBytes = encodeEcho(echo)
        assertEquals(echo, decode(echoBytes, echoBytes.size))
        assertNull(decode(byteArrayOf(99), 1))
    }
}
