package io.github.ilevs.peerlude.playback

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import android.os.Process
import android.os.SystemClock
import io.github.ilevs.peerlude.R
import io.github.ilevs.peerlude.text
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.FloatBuffer
import java.security.MessageDigest
import java.util.Locale
import java.util.logging.Logger

private class ModelFile(
    val url: String,
    val sha256: String,
    val bytes: Long,
) {
    val name get() = url.substringAfterLast('/')
}

// UVR_MDXNET_KARA_2 from Ultimate Vocal Remover (MIT), as ONNX in sherpa-onnx's model release; checked by its hash.
private val MDX =
    ModelFile(
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/source-separation-models/UVR_MDXNET_KARA_2.onnx",
        "c05b3b7a3ab73362c85511dd0386ad173f28570e23ce1d8d3f87391396a85c08",
        52_787_030L,
    )

// Deezer's Spleeter 2stems (MIT) as fp16 ONNX from sherpa-onnx, unpacked into this repository's release by
// .github/workflows/models.yml, as Android cannot unpack its .tar.bz2.
private const val MODELS_RELEASE = "https://github.com/ilevs/p2p-music/releases/download/karaoke-models"
private val SPLEETER =
    listOf(
        ModelFile(
            "$MODELS_RELEASE/vocals.fp16.onnx",
            "24cef84aedcd1fe87c0b743ef3370ad34dc1fabf6c9014d6128a75a538c7b668",
            19_681_017L,
        ),
        ModelFile(
            "$MODELS_RELEASE/accompaniment.fp16.onnx",
            "d14cea55793cc531a5875f5f4da08207d1c5ab9292e8e0099a104eecb014fcc0",
            19_681_024L,
        ),
    )
private const val PERCENT = 100

// MDX-Net slower than this leaves too little margin to keep ahead of playback: Spleeter then.
private const val MAX_MDX_RTF = 0.8f

// Marks a device MDX-Net was too slow on, so it starts with Spleeter next time.
private const val SLOW_MARKER = "mdx-too-slow"

// Marks a device the model ran on in the probe's own process, so the next switch skips the probe.
private const val PROBED_MARKER = "probed"

/** The karaoke models' folder in the app's files. */
const val KARAOKE_DIR = "karaoke"
private const val MDX_RATE = 44_100f
private const val MS_PER_S = 1_000
private const val COPY_BUFFER = 64 * 1024

// The model was trained at 44.1 kHz. shortcut: 48 kHz runs through it as is, its bins land 9 % higher; resample
// if the karaoke of 48 kHz releases sounds worse.
private val SAMPLE_RATES = setOf(44_100, 48_000)
private val MDX_SHAPE = longArrayOf(1, 4, DIM_F.toLong(), DIM_T.toLong())
private val SPLEETER_SHAPE = longArrayOf(2, 1, 512, 1024)

// Shows in logcat under the tag "peerlude"; the emulator check reads the karaoke metrics from it.
private val log = Logger.getLogger("peerlude")

sealed interface KaraokeState {
    data object Off : KaraokeState

    data class Downloading(
        val percent: Int,
    ) : KaraokeState

    /** On, the model separates the first chunk. */
    data object Preparing : KaraokeState

    data object On : KaraokeState

    data class Failed(
        val reason: String,
    ) : KaraokeState
}

/**
 * Karaoke: the vocals of what the player plays removed on the device, downloaded once on the first use: by MDX-Net on
 * 64-bit devices, by the lighter Spleeter on 32-bit ones (older head units) and wherever MDX-Net does not keep up.
 * [voice] keeps that much of the vocals (0 to 1). [restart] makes the player flush its audio (a seek to where it is),
 * the moment a [KaraokeProcessor] picks the change up.
 */
class Karaoke(
    private val dir: File,
    private val client: OkHttpClient,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val probe: (isMdx: Boolean) -> String?,
    private val restart: () -> Unit,
) {
    private val mutableState = MutableStateFlow<KaraokeState>(KaraokeState.Off)
    val state: StateFlow<KaraokeState> = mutableState.asStateFlow()

    private val is64Bit = Process.is64Bit()

    @Volatile
    var voice = 0f

    @Volatile
    private var separator: Separator? = null

    @Volatile
    private var isOn = false

    @Volatile
    private var switchedAt = 0L

    /** The processor to put into the player's audio path. */
    val processor = KaraokeProcessor(::split)

    fun setOn(on: Boolean) {
        if (on == isOn) return
        isOn = on
        if (!on) {
            mutableState.value = KaraokeState.Off
            restart()
            return
        }
        scope.launch {
            val failure =
                withContext(io) {
                    try {
                        load()
                        null
                    } catch (e: IOException) {
                        e
                    } catch (e: OrtException) {
                        e
                    } catch (e: IllegalStateException) {
                        e
                    } catch (e: UnsatisfiedLinkError) {
                        // ONNX Runtime's native library did not load on this device: a message, not a crash.
                        e
                    } catch (e: OutOfMemoryError) {
                        // Two Spleeter models did not fit a TV's small heap.
                        e
                    }
                }
            when {
                !isOn -> {
                    // Switched off while loading: the download may have shown its progress since.
                    mutableState.value = KaraokeState.Off
                }

                failure != null -> {
                    log.warning { "karaoke model: $failure" }
                    isOn = false
                    mutableState.value = KaraokeState.Failed(failure.message ?: failure.toString())
                }

                else -> {
                    mutableState.value = KaraokeState.Preparing
                    switchedAt = SystemClock.elapsedRealtime()
                    restart()
                }
            }
        }
    }

    // Downloads the model if it is not there yet, and opens it. Blocking.
    private fun load() {
        if (separator != null) return
        val isMdx = is64Bit && !File(dir, SLOW_MARKER).exists()
        val files = if (isMdx) listOf(MDX) else SPLEETER
        files.forEachIndexed { i, model ->
            val file = File(dir, model.name)
            if (!file.exists()) download(file, model) { percent -> (i * PERCENT + percent) / files.size }
        }
        // The owner's 32-bit Haier TV closed the app on the karaoke button, which no catch could stop: a native crash
        // or a kill for memory now costs only the probe's process.
        if (!is64Bit && !File(dir, PROBED_MARKER).exists()) {
            val probeStarted = SystemClock.elapsedRealtime()
            probe(isMdx)?.let { throw IOException(it) }
            log.info { "karaoke model: probe passed in ${SystemClock.elapsedRealtime() - probeStarted} ms" }
            File(dir, PROBED_MARKER).createNewFile()
        }
        val started = SystemClock.elapsedRealtime()
        val (loaded, sessions) = openModel(dir, isMdx)
        log.info { "karaoke model: loaded in ${SystemClock.elapsedRealtime() - started} ms" }
        if (isMdx && !keepsUp(loaded)) {
            log.warning { "karaoke: MDX-Net is too slow here, switching to Spleeter" }
            sessions.forEach { it.close() }
            File(dir, SLOW_MARKER).createNewFile()
            load()
        } else {
            separator = loaded
        }
    }

    // One chunk of silence through the model while the original still plays, so a slow device never goes silent.
    private fun keepsUp(model: Separator): Boolean {
        val started = SystemClock.elapsedRealtime()
        model.instrumental(FloatArray(model.chunk), FloatArray(model.chunk))
        val rtf = (SystemClock.elapsedRealtime() - started) * MDX_RATE / MS_PER_S / model.chunk
        log.info { "karaoke model: test chunk rtf ${"%.3f".format(Locale.ROOT, rtf)}" }
        return rtf <= MAX_MDX_RTF
    }

    // [overall] turns this file's percent into the percent of all files.
    private fun download(
        file: File,
        model: ModelFile,
        overall: (Int) -> Int,
    ) {
        val started = SystemClock.elapsedRealtime()
        mutableState.value = KaraokeState.Downloading(0)
        dir.mkdirs()
        val part = File(dir, "${file.name}.part")
        val digest = MessageDigest.getInstance("SHA-256")
        client.newCall(Request.Builder().url(model.url).build()).execute().use { response ->
            val body = response.body?.takeIf { response.isSuccessful }
            ensure(body != null) { text(R.string.karaoke_download_failed, response.code) }
            val percent = { total: Long -> overall((total * PERCENT / model.bytes).toInt()) }
            part.outputStream().use { out -> body?.byteStream()?.use { copy(it, out, digest, percent) } }
        }
        ensure(isOn) { text(R.string.karaoke_turned_off) }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        if (hash != model.sha256) part.delete()
        ensure(hash == model.sha256) { text(R.string.karaoke_download_broken) }
        ensure(part.renameTo(file)) { text(R.string.karaoke_not_saved) }
        log.info { "karaoke model: downloaded in ${SystemClock.elapsedRealtime() - started} ms" }
    }

    // Copies until the end or until karaoke is switched off, with the progress in [state].
    private fun copy(
        input: InputStream,
        out: OutputStream,
        digest: MessageDigest,
        percent: (Long) -> Int,
    ) {
        val buffer = ByteArray(COPY_BUFFER)
        var total = 0L
        while (isOn) {
            val n = input.read(buffer)
            if (n < 0) break
            out.write(buffer, 0, n)
            digest.update(buffer, 0, n)
            total += n
            mutableState.value = KaraokeState.Downloading(percent(total))
        }
    }

    private fun ensure(
        condition: Boolean,
        message: () -> String,
    ) {
        if (!condition) throw IOException(message())
    }

    // Called by the processor at each flush, on the playback thread.
    private fun split(sampleRate: Int): Split? {
        val separator = separator
        return when {
            !isOn || separator == null -> {
                null
            }

            sampleRate !in SAMPLE_RATES -> {
                mutableState.value = KaraokeState.Failed(text(R.string.karaoke_sample_rate, sampleRate))
                null
            }

            else -> {
                if (state.value == KaraokeState.On) mutableState.value = KaraokeState.Preparing
                log.info { "karaoke: separating from the flush on" }
                Split(sampleRate, separator, { voice }, Events())
            }
        }
    }

    private inner class Events : SplitEvents {
        private val flushedAt = SystemClock.elapsedRealtime()

        override fun onChunk(
            computeMs: Long,
            audioMs: Long,
        ) {
            log.info {
                "karaoke chunk: $computeMs ms for $audioMs ms, rtf ${"%.3f".format(
                    Locale.ROOT,
                    computeMs.toFloat() / audioMs,
                )}"
            }
        }

        override fun onFirstSound() {
            // The switch counts once, from the model ready to the sound; a later seek counts from itself.
            val switched = switchedAt
            switchedAt = 0
            val (since, after) = if (switched > 0) switched to "switch" else flushedAt to "seek"
            log.info { "karaoke: sound ${SystemClock.elapsedRealtime() - since} ms after the $after" }
            if (isOn) mutableState.value = KaraokeState.On
        }

        override fun onModelFailed(error: Exception) {
            log.warning { "karaoke model failed: $error" }
            mutableState.value = KaraokeState.Failed(error.message ?: error.toString())
        }
    }
}

/** The separator for [isMdx] or Spleeter, from the models in [dir], and its sessions to close. Blocking. */
internal fun openModel(
    dir: File,
    isMdx: Boolean,
): Pair<Separator, List<OrtSession>> {
    val env = OrtEnvironment.getEnvironment()
    val names = if (isMdx) listOf(MDX.name) else SPLEETER.map { it.name }
    val sessions = names.map { env.createSession(File(dir, it).path, OrtSession.SessionOptions()) }
    val separator =
        if (isMdx) {
            mdxSeparator { run(sessions[0], it, MDX_SHAPE) }
        } else {
            spleeterSeparator({ run(sessions[0], it, SPLEETER_SHAPE) }, { run(sessions[1], it, SPLEETER_SHAPE) })
        }
    return separator to sessions
}

/** Opens the downloaded model and separates one chunk of silence, as [KaraokeProbe] does in its own process. */
fun probeModel(
    dir: File,
    isMdx: Boolean,
) {
    val (separator, sessions) = openModel(dir, isMdx)
    try {
        separator.instrumental(FloatArray(separator.chunk), FloatArray(separator.chunk))
    } finally {
        sessions.forEach { it.close() }
    }
}

private fun run(
    session: OrtSession,
    spectrum: FloatArray,
    shape: LongArray,
): FloatArray {
    val env = OrtEnvironment.getEnvironment()
    try {
        OnnxTensor.createTensor(env, FloatBuffer.wrap(spectrum), shape).use { input ->
            session.run(mapOf(session.inputNames.first() to input)).use { result ->
                val out = FloatArray(spectrum.size)
                (result[0] as OnnxTensor).floatBuffer.get(out)
                return out
            }
        }
    } catch (e: OrtException) {
        throw IllegalStateException(e)
    }
}
