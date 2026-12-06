package io.github.ilevs.peerlude.playback

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.os.SystemClock
import io.github.ilevs.peerlude.R
import io.github.ilevs.peerlude.exitReport
import io.github.ilevs.peerlude.text
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private const val ERROR = "error"
private const val PROBE_TIMEOUT_S = 180L
private const val EXIT_WAIT_MS = 3_000L
private const val EXIT_POLL_MS = 200L

/**
 * Opens the karaoke model and separates one chunk of silence in a process of its own (":karaoke" in the manifest):
 * a native crash of ONNX Runtime, or the system killing it for memory, costs this process, not the app.
 */
class KaraokeProbe : Service() {
    private val messenger =
        Messenger(
            Handler(Looper.getMainLooper()) { message ->
                val reply = message.replyTo
                val isMdx = message.arg1 == 1
                thread(name = "karaoke-probe") {
                    val error = runCatching { probeModel(File(filesDir, KARAOKE_DIR), isMdx) }.exceptionOrNull()
                    val answer = Message.obtain()
                    answer.data = Bundle().apply { putString(ERROR, error?.toString()) }
                    runCatching { reply.send(answer) }
                }
                true
            },
        )

    override fun onBind(intent: Intent): IBinder = messenger.binder
}

/** Null when [KaraokeProbe] opened the model and separated a chunk, else why not. Blocking, off the main thread. */
fun probeKaraoke(
    context: Context,
    isMdx: Boolean,
): String? {
    val started = SystemClock.elapsedRealtime()
    val result = LinkedBlockingQueue<String>()
    val replies = HandlerThread("karaoke-probe-replies").apply { start() }
    val connection =
        object : ServiceConnection {
            override fun onServiceConnected(
                name: ComponentName,
                binder: IBinder,
            ) {
                val answers = Messenger(Handler(replies.looper) { result.offer(it.data.getString(ERROR).orEmpty()) })
                val ask = Message.obtain().apply { arg1 = if (isMdx) 1 else 0 }.apply { replyTo = answers }
                // A probe that died already reports itself through onServiceDisconnected.
                runCatching { Messenger(binder).send(ask) }.onFailure { if (it !is RemoteException) throw it }
            }

            override fun onServiceDisconnected(name: ComponentName) {
                result.offer(text(R.string.karaoke_crashes, lastProbeExit(context, started)))
            }
        }
    context.bindService(Intent(context, KaraokeProbe::class.java), connection, Context.BIND_AUTO_CREATE)
    try {
        val answer = result.poll(PROBE_TIMEOUT_S, TimeUnit.SECONDS)
        return answer?.ifEmpty { null } ?: text(R.string.karaoke_probe_slow, PROBE_TIMEOUT_S).takeIf { answer == null }
    } finally {
        context.unbindService(connection)
        replies.quitSafely()
    }
}

// How the probe's process ended, as the system recorded it (Android 11+), which shows up a moment after its death.
internal fun lastProbeExit(
    context: Context,
    since: Long,
): String {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return "?"
    val manager = context.getSystemService(ActivityManager::class.java)
    val sinceWall = System.currentTimeMillis() - (SystemClock.elapsedRealtime() - since)
    val deadline = SystemClock.elapsedRealtime() + EXIT_WAIT_MS
    var exit: ApplicationExitInfo? = null
    while (exit == null && SystemClock.elapsedRealtime() < deadline) {
        exit =
            manager
                .getHistoricalProcessExitReasons(context.packageName, 0, 0)
                .firstOrNull { it.processName.endsWith(":karaoke") && it.timestamp >= sinceWall }
        if (exit == null) SystemClock.sleep(EXIT_POLL_MS)
    }
    return exit?.let(::exitReport) ?: "?"
}
