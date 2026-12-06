package io.github.ilevs.peerlude.cast

import io.github.ilevs.peerlude.catalog.LyricLine
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer

/** The service a TV running Peerlude announces on the local network, for a phone to sing through. */
const val TV_SERVICE = "_peerlude._udp"

// The datagrams between a phone and a TV running Peerlude, all on the TV's one UDP port.
private const val AUDIO: Byte = 1
private const val SCENE: Byte = 2
private const val ECHO: Byte = 3

// Type, sequence number, sample rate, channels, track position.
internal const val AUDIO_HEADER = Byte.SIZE_BYTES + Int.SIZE_BYTES + Int.SIZE_BYTES + Byte.SIZE_BYTES + Long.SIZE_BYTES
private const val ECHO_SIZE = Byte.SIZE_BYTES + Int.SIZE_BYTES + Int.SIZE_BYTES + Long.SIZE_BYTES
internal const val MAX_DATAGRAM = 60_000

/** 16-bit PCM, little-endian and interleaved as the player made it, from [positionMs] of the track. */
class TvAudio(
    val seq: Int,
    val sampleRate: Int,
    val channels: Int,
    val positionMs: Long,
    val pcm: ByteArray,
    val offset: Int = 0,
    val length: Int = pcm.size,
)

/** The TV's answer to a datagram: how long until what it carried is heard, and the track position heard now. */
data class TvEcho(
    val seq: Int,
    val holdMs: Int,
    val positionMs: Long,
)

/** What the TV shows while a phone sings through it: the track and its synced lyrics, if any. */
data class TvShow(
    val title: String,
    val artist: String,
    val lines: List<LyricLine>?,
)

internal fun encodeAudio(audio: TvAudio): ByteArray =
    ByteBuffer
        .allocate(AUDIO_HEADER + audio.length)
        .put(AUDIO)
        .putInt(audio.seq)
        .putInt(audio.sampleRate)
        .put(audio.channels.toByte())
        .putLong(audio.positionMs)
        .put(audio.pcm, audio.offset, audio.length)
        .array()

internal fun encodeEcho(echo: TvEcho): ByteArray =
    ByteBuffer
        .allocate(ECHO_SIZE)
        .put(ECHO)
        .putInt(echo.seq)
        .putInt(echo.holdMs)
        .putLong(echo.positionMs)
        .array()

/** The scene as one datagram; the lyrics are left out if they would not fit. */
internal fun encodeShow(show: TvShow): ByteArray {
    val json = JSONObject().put("title", show.title).put("artist", show.artist)
    show.lines?.let { lines ->
        json.put("lines", JSONArray(lines.map { JSONArray().put(it.timeMs).put(it.text) }))
    }
    val bytes = json.toString().toByteArray()
    if (bytes.size + 1 > MAX_DATAGRAM && show.lines != null) return encodeShow(show.copy(lines = null))
    return byteArrayOf(SCENE) + bytes
}

/** One datagram from the other side: [TvAudio], [TvShow] or [TvEcho]; null for anything else. */
internal fun decode(
    data: ByteArray,
    length: Int,
): Any? =
    runCatching {
        val buffer = ByteBuffer.wrap(data, 0, length)
        when (buffer.get()) {
            AUDIO -> {
                val seq = buffer.int
                val rate = buffer.int
                val channels = buffer.get().toInt()
                val position = buffer.long
                TvAudio(seq, rate, channels, position, data, AUDIO_HEADER, length - AUDIO_HEADER)
            }

            ECHO -> {
                TvEcho(buffer.int, buffer.int, buffer.long)
            }

            SCENE -> {
                val json = JSONObject(String(data, 1, length - 1))
                val lines =
                    json.optJSONArray("lines")?.let { array ->
                        List(array.length()) {
                            val line = array.getJSONArray(it)
                            LyricLine(line.getLong(0), line.getString(1))
                        }
                    }
                TvShow(json.optString("title"), json.optString("artist"), lines)
            }

            else -> {
                null
            }
        }
    }.getOrNull()
