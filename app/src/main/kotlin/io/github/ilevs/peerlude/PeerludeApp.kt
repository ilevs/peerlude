package io.github.ilevs.peerlude

import android.app.Application
import java.io.File

// Enough of the trace to name the cause on a photo of the screen.
private const val CRASH_CHARS = 3_000

/** Where the last crash's trace waits to be shown at the next launch. */
fun crashFile(app: Application) = File(app.filesDir, "last-crash.txt")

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
    }
}
