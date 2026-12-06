package io.github.ilevs.peerlude

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.File

// Enough of the trace to name the cause on a photo of the screen.
private const val CRASH_CHARS = 3_000

/** Where the last crash's trace waits to be shown at the next launch. */
fun crashFile(app: Application) = File(app.filesDir, "last-crash.txt")

// The native trace is a protobuf: its readable strings (signal, abort message, frames) are enough to name the cause.
private val readable = Regex("[\\x20-\\x7e]{6,}")

// Memory maps and build paths in the trace: noise on a photo.
private val noise = Regex("^(/system/|/apex/|/vendor/|/data/app/|/dev/|\\[anon).*")

/** What the system recorded of a process that ended: the reason, and the readable part of a native crash's trace. */
@RequiresApi(Build.VERSION_CODES.R)
fun exitReport(exit: ApplicationExitInfo): String {
    val trace =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && exit.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) {
            exit.traceInputStream?.use { input ->
                readable
                    .findAll(String(input.readBytes(), Charsets.ISO_8859_1))
                    .map { it.value }
                    .filterNot { noise.matches(it) }
                    .distinct()
                    .joinToString("\n")
            }
        } else {
            null
        }
    return listOfNotNull("exit reason ${exit.reason}, status ${exit.status}", exit.description, trace)
        .joinToString("\n")
        .take(CRASH_CHARS)
}

class PeerludeApp : Application() {
    val graph: AppGraph by lazy { AppGraph(this) }

    // The args arrive as an array and getString takes only varargs; the copy is of a few words per message.
    @Suppress("SpreadOperator")
    override fun onCreate() {
        super.onCreate()
        // Before anything that builds a message: the app's resources follow the system or per-app language.
        Texts.lookup = { id, args -> getString(id, *args) }
        // A TV or a head unit has no logcat at hand: the next launch shows what crashed.
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { crashFile(this).writeText(error.stackTraceToString().take(CRASH_CHARS)) }
            previous?.uncaughtException(thread, error)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) keepNativeCrash()
    }

    // A crash in native code skips the handler above; the system keeps its record, shown once at the next launch.
    @RequiresApi(Build.VERSION_CODES.R)
    private fun keepNativeCrash() {
        val seen = File(filesDir, "last-exit-seen").takeIf { it.exists() }?.readText()
        val exit =
            getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(packageName, 0, 0)
                .firstOrNull { it.processName == packageName }
                ?.takeIf { it.reason == ApplicationExitInfo.REASON_CRASH_NATIVE }
                ?.takeIf { getProcessName() == packageName && seen != "${it.timestamp}" }
                ?: return
        File(filesDir, "last-exit-seen").writeText(exit.timestamp.toString())
        runCatching { crashFile(this).writeText(exitReport(exit)) }
    }
}
