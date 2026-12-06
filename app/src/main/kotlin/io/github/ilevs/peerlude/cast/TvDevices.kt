package io.github.ilevs.peerlude.cast

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.logging.Logger
import kotlin.concurrent.thread

private const val BYTES_PER_SAMPLE = 2
private const val MS_PER_S = 1_000L
private const val NS_PER_S = 1_000_000_000L
private const val SPEAKER_BUFFER_MS = 250
private const val UINT_MASK = 0xFFFF_FFFFL

// The mic is read in blocks of about 3 ms and kept for half a second; older sound is never sent.
private const val MIC_BLOCK = 128
private const val RING_S_PARTS = 2
private const val BACKLOG_PARTS = 100

private val log = Logger.getLogger("peerlude")

/** The TV's speaker for [TvReceiver]: a low-latency AudioTrack. */
class AndroidSpeaker(
    private val sampleRate: Int,
    channels: Int,
) : Speaker {
    private val frameBytes = channels * BYTES_PER_SAMPLE
    private val track =
        AudioTrack
            .Builder()
            .setAudioAttributes(
                AudioAttributes
                    .Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            ).setAudioFormat(
                AudioFormat
                    .Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO)
                    .build(),
            ).setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setBufferSizeInBytes(
                maxOf(
                    AudioTrack.getMinBufferSize(
                        sampleRate,
                        AudioFormat.CHANNEL_OUT_STEREO,
                        AudioFormat.ENCODING_PCM_16BIT,
                    ),
                    (sampleRate * frameBytes * SPEAKER_BUFFER_MS / MS_PER_S).toInt(),
                ),
            ).build()
    private val timestamp = AudioTimestamp()
    private var written = 0L

    override fun write(
        pcm: ByteArray,
        offset: Int,
        length: Int,
    ) {
        val bytes = track.write(pcm, offset, length, AudioTrack.WRITE_NON_BLOCKING)
        if (bytes > 0) written += bytes / frameBytes
    }

    override fun play() = track.play()

    override fun bufferedMs(): Int = framesToMs(written - (track.playbackHeadPosition.toLong() and UINT_MASK))

    override fun untilHeardMs(): Int {
        val buffered = bufferedMs()
        if (!track.getTimestamp(timestamp)) return buffered
        val presented = timestamp.framePosition + (System.nanoTime() - timestamp.nanoTime) * sampleRate / NS_PER_S
        return maxOf(buffered, framesToMs(written - presented))
    }

    override fun underruns(): Int = track.underrunCount

    override fun release() = track.release()

    private fun framesToMs(frames: Long) = (frames * MS_PER_S / sampleRate).toInt()
}

/**
 * The phone's mic for [TvSender], recorded as the source made for singing (Android 10+; the plain mic before) at the
 * player's sample rate, so the voice mixes in sample for sample. Only the freshest sound is handed out.
 */
class PhoneMic(
    private val context: Context,
) : Mic {
    private val mutableOn = MutableStateFlow(false)

    /** Whether the voice goes to the TV. */
    val isOn: StateFlow<Boolean> = mutableOn.asStateFlow()
    private val lock = Object()
    private var record: AudioRecord? = null
    private var rate = 0
    private var ring = ShortArray(0)
    private var written = 0L
    private var read = 0L
    private var stampFrame = 0L
    private var stampNs = 0L

    fun setOn(on: Boolean) {
        mutableOn.value = on
    }

    override fun take(
        into: ShortArray,
        frames: Int,
        sampleRate: Int,
    ): Long? {
        if (!isOn.value) {
            stop()
        } else if (record == null || rate != sampleRate) {
            start(sampleRate)
        }
        if (record == null) return null
        synchronized(lock) {
            // More than a block behind: skip to the freshest sound rather than send the voice late.
            if (written - read > frames + MIC_BLOCK + sampleRate / BACKLOG_PARTS) read = written - frames
            val first = read
            for (i in 0 until frames) {
                into[i] = if (read < written) ring[(read++ % ring.size).toInt()] else 0
            }
            return System.nanoTime() - (stampNs + (first - stampFrame) * NS_PER_S / sampleRate)
        }
    }

    private fun start(sampleRate: Int) {
        stop()
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            mutableOn.value = false
            return
        }
        val source =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaRecorder.AudioSource.VOICE_PERFORMANCE
            } else {
                MediaRecorder.AudioSource.MIC
            }
        val minimum =
            AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
        val opened =
            runCatching {
                AudioRecord(source, sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minimum)
            }.getOrNull()?.takeIf { it.state == AudioRecord.STATE_INITIALIZED }
        if (opened == null) {
            log.warning("tv link: the mic does not record at $sampleRate Hz")
            mutableOn.value = false
            return
        }
        synchronized(lock) {
            ring = ShortArray(sampleRate / RING_S_PARTS)
            written = 0
            read = 0
            stampFrame = 0
            stampNs = System.nanoTime()
        }
        rate = sampleRate
        record = opened
        opened.startRecording()
        thread(name = "tv-mic", isDaemon = true) { capture(opened) }
        log.info("tv link: mic on at $sampleRate Hz, source $source, buffer $minimum bytes")
    }

    private fun capture(from: AudioRecord) {
        val block = ShortArray(MIC_BLOCK)
        val stamp = AudioTimestamp()
        while (record === from) {
            val count = from.read(block, 0, block.size)
            if (count <= 0) break
            val hasStamp = from.getTimestamp(stamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS
            synchronized(lock) {
                for (i in 0 until count) ring[(written++ % ring.size).toInt()] = block[i]
                // Without the device's timestamp: the block just read was captured about now.
                stampFrame = if (hasStamp) stamp.framePosition else written
                stampNs = if (hasStamp) stamp.nanoTime else System.nanoTime()
            }
        }
    }

    override fun close() {
        mutableOn.value = false
        stop()
    }

    private fun stop() {
        val open = record ?: return
        record = null
        runCatching { open.stop() }
        open.release()
    }
}
