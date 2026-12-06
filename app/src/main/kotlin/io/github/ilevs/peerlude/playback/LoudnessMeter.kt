package io.github.ilevs.peerlude.playback

import android.content.Context
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

private const val HISTORY = 64
private const val FULL_SCALE = 32_768f

// Every n-th sample is enough for a loudness envelope, and keeps the audio thread's work small.
private const val SAMPLE_STEP = 4

/**
 * Keeps the loudness of each buffer of PCM the player's sink plays, for the player's glow to pulse with. Reads the
 * decoded audio itself (see [MeteredRenderers]), so it needs no microphone permission, unlike Visualizer.
 */
@OptIn(UnstableApi::class) // AudioBufferSink, the way to see the decoded audio
class LoudnessMeter : TeeAudioProcessor.AudioBufferSink {
    private val times = LongArray(HISTORY)
    private val levels = FloatArray(HISTORY)

    @Volatile
    private var next = 0

    @Volatile
    private var isPcm16 = false

    /**
     * The loudness (0 to 1) of the audio processed [agoMs] before now. The sink processes audio this far ahead of
     * the speaker, so the glow reads the past to stay on the beat.
     */
    fun level(agoMs: Long): Float {
        val at = SystemClock.elapsedRealtime() - agoMs
        val last = next
        // Newest first: the first buffer processed before [at] is the one playing at [at].
        return (1..HISTORY).map { (last - it + HISTORY) % HISTORY }.firstOrNull { times[it] in 1..at }?.let {
            levels[it]
        } ?: 0f
    }

    override fun flush(
        sampleRateHz: Int,
        channelCount: Int,
        encoding: Int,
    ) {
        // Float output and other encodings stay unmeasured: the glow then stays still.
        isPcm16 = encoding == C.ENCODING_PCM_16BIT
    }

    override fun handleBuffer(buffer: ByteBuffer) {
        if (!isPcm16) return
        val samples = buffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        var sum = 0.0
        var count = 0
        for (i in 0 until samples.remaining() step SAMPLE_STEP) {
            val sample = samples[i] / FULL_SCALE
            sum += sample * sample
            count++
        }
        val slot = next
        levels[slot] = if (count > 0) sqrt(sum / count).toFloat() else 0f
        times[slot] = SystemClock.elapsedRealtime()
        next = (slot + 1) % HISTORY
    }
}

/**
 * The player's renderers with [karaoke], then [meter], [video] (the karaoke for a TV) and [tv] (the stream to a TV
 * running Peerlude) in the audio path.
 */
@OptIn(UnstableApi::class) // DefaultAudioSink.Builder, the way to add an audio processor
class MeteredRenderers(
    context: Context,
    private val meter: LoudnessMeter,
    private val karaoke: AudioProcessor,
    private val video: TeeAudioProcessor.AudioBufferSink,
    private val tv: TeeAudioProcessor.AudioBufferSink,
) : DefaultRenderersFactory(context) {
    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink =
        DefaultAudioSink
            .Builder(context)
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
            .setAudioProcessors(
                arrayOf(karaoke, TeeAudioProcessor(meter), TeeAudioProcessor(video), TeeAudioProcessor(tv)),
            ).build()
}
