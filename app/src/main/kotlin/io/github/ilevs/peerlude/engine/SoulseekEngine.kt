package io.github.ilevs.peerlude.engine

import io.github.ilevs.peerlude.R
import io.github.ilevs.peerlude.engine.SoulseekApi.Companion.FAILED
import io.github.ilevs.peerlude.engine.SoulseekApi.Companion.QUEUED
import io.github.ilevs.peerlude.text
import java.io.File
import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger

private const val SCHEME = "soulseek://"
private val log = Logger.getLogger("peerlude")
private const val SEARCH_MS = 15_000L
private const val SEARCH_POLL_MS = 250L
private const val POLL_MS = 100L
private const val LISTEN_PORT = 2234
private const val FIELDS = 6
private const val MAX_NAME = 100
private val UnsafeName = Regex("[^\\p{L}\\p{N} ._-]+")

/** A file someone shares on Soulseek, with what their search answer said about them. */
data class SoulseekFile(
    val user: String,
    val path: String,
    val size: Long,
    val freeSlots: Int = 0,
    val speed: Int = 0,
    /** Uploads waiting at the user before ours would start. */
    val queue: Int = 0,
) {
    /** The remote folder; Soulseek paths use backslashes. */
    val folder: String get() = path.take(maxOf(path.lastIndexOf('\\'), path.lastIndexOf('/'), 0))
    val name: String get() = path.substringAfterLast('\\').substringAfterLast('/')
}

/** `soulseek://<user>/<path>?<size>`, URL-encoded, so a queued track can be fetched again after a failure. */
fun SoulseekFile.toUri(): String = "$SCHEME${encode(user)}/${encode(path)}?$size"

fun parseSoulseekUri(uri: String): SoulseekFile? {
    if (!uri.startsWith(SCHEME)) return null
    val user = uri.removePrefix(SCHEME).substringBefore('/')
    val path = uri.substringAfter("$SCHEME$user/").substringBefore('?')
    val size = uri.substringAfterLast('?').toLongOrNull()
    return if (size == null ||
        user.isEmpty() ||
        path.isEmpty()
    ) {
        null
    } else {
        SoulseekFile(decode(user), decode(path), size)
    }
}

private fun encode(text: String) = URLEncoder.encode(text, Charsets.UTF_8.name())

private fun decode(text: String) = URLDecoder.decode(text, Charsets.UTF_8.name())

// Field order of a search line, see native/soulseek.
private const val USER = 0
private const val SLOTS = 1
private const val SPEED = 2
private const val QUEUE = 3
private const val SIZE = 4
private const val PATH = 5

internal fun parseSearch(lines: String): List<SoulseekFile> =
    lines
        .lineSequence()
        .map { it.split('\t', limit = FIELDS) }
        .filter { it.size == FIELDS }
        .mapNotNull { f ->
            f[SIZE].toLongOrNull()?.let {
                val number = { field: Int -> f[field].toIntOrNull() ?: 0 }
                SoulseekFile(f[USER], f[PATH], it, number(SLOTS), number(SPEED), number(QUEUE))
            }
        }.toList()

/**
 * Soulseek downloads for the player: each file comes whole from one user, in order, into a `.part` file
 * that becomes the file when done. Blocking calls: use them off the main thread.
 */
class SoulseekEngine(
    val dir: File,
    private val api: () -> SoulseekApi = { SoulseekNative },
) {
    private val downloads = mutableMapOf<SoulseekFile, Long>()

    /** Users who refused or kept us waiting in a race of this run: the next ranking puts them last. */
    val failedUsers: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // The login and password of the live session; null before the first login and after a refused one.
    private var account: Pair<String, String>? = null

    /**
     * Logs in when the session is gone, e.g. after the phone changed networks, or when the login or password changed
     * in the settings. A [share] change alone waits for the next login: it would cut a track on its way.
     */
    @Synchronized
    fun connect(
        login: String,
        password: String,
        share: Boolean,
    ) {
        val wanted = login to password
        if (wanted == account && api().isOnline()) return
        // The old account's session still holds the listen port the new one needs.
        if (wanted != account) api().disconnect()
        account = null
        // Sharing what we downloaded keeps us off the ban lists of users who refuse leechers.
        val error = api().login(login, password, if (share) dir.path else "", LISTEN_PORT)
        if (error != null) throw IOException(loginError(error))
        account = wanted
        downloads.clear()
    }

    /**
     * Logs in at once, not at the next search, so a login changed in the settings works without a restart; a blank
     * [login] logs out. Null when that worked, else why not, in the user's words.
     */
    fun login(
        login: String,
        password: String,
        share: Boolean,
    ): String? {
        if (login.isBlank()) {
            disconnect()
            return null
        }
        val started = System.currentTimeMillis()
        return try {
            connect(login, password, share)
            log.info { "soulseek ready in ${System.currentTimeMillis() - started} ms" }
            null
        } catch (e: IOException) {
            log.info { "soulseek login failed in ${System.currentTimeMillis() - started} ms: ${e.message}" }
            e.message
        }
    }

    /** Logs out and stops the client's threads. */
    @Synchronized
    fun disconnect() {
        api().disconnect()
        account = null
        downloads.clear()
    }

    /**
     * Searches everyone, or [user] alone, until the answers so far are [enough] or [SEARCH_MS] pass: users behind
     * NAT answer through the server, the first of them about five seconds in, so a fixed short window finds nothing.
     */
    fun search(
        query: String,
        user: String? = null,
        enough: (List<SoulseekFile>) -> Boolean,
    ): List<SoulseekFile> {
        // One user's shares alone, when given: a search of everyone can miss them among many answers.
        if (user == null) api().search(query, 0) else api().searchUser(user, query)
        val deadline = System.currentTimeMillis() + SEARCH_MS
        var files = emptyList<SoulseekFile>()
        while (System.currentTimeMillis() < deadline && !enough(files)) {
            Thread.sleep(SEARCH_POLL_MS)
            files = parseSearch(api().results(query))
        }
        return files
    }

    /** Starts [file] unless it is already on its way or on disk. Returns its download id, or 0 if done before. */
    @Synchronized
    fun download(file: SoulseekFile): Long {
        val running = downloads[file]?.takeIf { api().status(it) != FAILED }
        return when {
            running != null -> {
                running
            }

            target(file).length() == file.size -> {
                0L
            }

            else -> {
                api().download(file.user, file.path, file.size, folderOf(file).path).also {
                    if (it == FAILED) throw IOException(text(R.string.soulseek_download_refused, file.name))
                    downloads[file] = it
                }
            }
        }
    }

    /** Bytes of [file] on disk, [QUEUED] while waiting for the user's slot, [FAILED] when it failed. */
    @Synchronized
    fun progress(file: SoulseekFile): Long {
        if (target(file).length() == file.size) return file.size
        return downloads[file]?.let { api().status(it) } ?: FAILED
    }

    @Synchronized
    fun cancel(file: SoulseekFile) {
        downloads.remove(file)?.let { api().cancel(it) }
    }

    /**
     * Asks every one of [candidates] for its file at once and keeps the first that starts sending,
     * cancelling the rest: a free slot on paper still often means a queue. Null if none starts in [waitMs].
     */
    fun race(
        candidates: List<SoulseekFile>,
        waitMs: Long,
    ): SoulseekFile? {
        val started = candidates.filter { runCatching { download(it) }.isSuccess }
        val deadline = System.currentTimeMillis() + waitMs
        var winner: SoulseekFile? = null
        while (winner == null && System.currentTimeMillis() < deadline && started.any { progress(it) != FAILED }) {
            winner = started.firstOrNull { progress(it) > 0 }
            if (winner == null) Thread.sleep(POLL_MS)
        }
        // A loser who was still sending nothing when another won is not a failure; one who refused is.
        started
            .filter { it != winner && (winner == null || progress(it) == FAILED) }
            .forEach { failedUsers += it.user }
        started.filter { it != winner }.forEach(::cancel)
        return winner
    }

    /** Deletes the finished downloads [under] a folder except [keep], and forgets them so that they download again. */
    @Synchronized
    fun clear(
        keep: File?,
        under: File = dir,
    ) {
        // Unfinished ones (.part) stay: their transfers are still running.
        under.walk().filter { it.isFile && it != keep && !it.name.endsWith(".part") }.forEach { it.delete() }
        downloads.entries.removeAll { (file, id) -> !target(file).exists() && api().status(id) == file.size }
    }

    /** Where [file] is, or will be when done; while downloading it is this name plus `.part`. */
    fun target(file: SoulseekFile): File = File(folderOf(file), file.name)

    // One folder per user and remote folder, so two albums' "01.mp3" never meet.
    private fun folderOf(file: SoulseekFile): File = File(File(dir, safeName(file.user)), safeName(file.folder))
}

/** The first of [folders] whose user starts sending its first track within [waitMs], or null. */
fun SoulseekEngine.raceFolders(
    folders: List<List<SoulseekFile>>,
    waitMs: Long,
): List<SoulseekFile>? = race(folders.map { it[0] }, waitMs)?.let { winner -> folders.first { it[0] == winner } }

// The server's reasons for a refused login, in the user's words; any other shows as the server put it.
private val LoginReasons =
    mapOf(
        "INVALIDPASS" to R.string.soulseek_invalid_password,
        "INVALIDUSERNAME" to R.string.soulseek_invalid_username,
        "SVRFULL" to R.string.soulseek_server_full,
    )

internal fun loginError(error: String): String =
    "Soulseek: " + (
        LoginReasons.entries
            .firstOrNull { it.key in error }
            ?.value
            ?.let { text(it) } ?: error
    )

// Names come from strangers: no separators, no "..", and short enough for the file system.
internal fun safeName(text: String): String =
    text
        .replace(UnsafeName, "_")
        .takeLast(MAX_NAME)
        .trimStart('.')
        .ifEmpty { "_" }

/** Waits until [file] has more than [position] bytes on disk; returns how many it has. */
internal fun SoulseekEngine.awaitBytes(
    file: SoulseekFile,
    position: Long,
    timeoutMs: Long,
): Long {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (true) {
        val have = progress(file)
        when {
            have > position || have == file.size -> {
                return have
            }

            have == FAILED -> {
                throw IOException(text(R.string.soulseek_download_broke, file.name))
            }

            System.currentTimeMillis() > deadline -> {
                val id = if (have == QUEUED) R.string.soulseek_user_queued else R.string.soulseek_user_stalled
                throw SoulseekStalledException(text(id, file.user, file.name))
            }
        }
        Thread.sleep(POLL_MS)
    }
}

/** A user sent nothing in time; asking the same user again will not help. */
class SoulseekStalledException(
    message: String,
) : IOException(message)
