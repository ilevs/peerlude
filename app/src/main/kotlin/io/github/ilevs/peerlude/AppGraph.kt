package io.github.ilevs.peerlude

import android.content.Context
import android.content.res.AssetManager
import android.content.res.Configuration.UI_MODE_TYPE_MASK
import android.content.res.Configuration.UI_MODE_TYPE_TELEVISION
import android.net.ConnectivityManager
import android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
import android.net.nsd.NsdManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import io.github.ilevs.peerlude.cast.AndroidSpeaker
import io.github.ilevs.peerlude.cast.CastController
import io.github.ilevs.peerlude.cast.Discovery
import io.github.ilevs.peerlude.cast.KaraokeCast
import io.github.ilevs.peerlude.cast.KaraokeVideo
import io.github.ilevs.peerlude.cast.LocalNetwork
import io.github.ilevs.peerlude.cast.MediaServer
import io.github.ilevs.peerlude.cast.PhoneMic
import io.github.ilevs.peerlude.cast.TvReceiver
import io.github.ilevs.peerlude.cast.TvSender
import io.github.ilevs.peerlude.cast.announceTv
import io.github.ilevs.peerlude.cast.openMedia
import io.github.ilevs.peerlude.catalog.CatalogController
import io.github.ilevs.peerlude.catalog.Deezer
import io.github.ilevs.peerlude.catalog.DeezerArtists
import io.github.ilevs.peerlude.catalog.Discogs
import io.github.ilevs.peerlude.catalog.ITunes
import io.github.ilevs.peerlude.catalog.ListenBrainz
import io.github.ilevs.peerlude.catalog.LocalTrack
import io.github.ilevs.peerlude.catalog.LrcLib
import io.github.ilevs.peerlude.catalog.Lyrics
import io.github.ilevs.peerlude.catalog.MusicBrainz
import io.github.ilevs.peerlude.catalog.RecommendController
import io.github.ilevs.peerlude.catalog.SeenIndex
import io.github.ilevs.peerlude.catalog.Tracklists
import io.github.ilevs.peerlude.catalog.VibeController
import io.github.ilevs.peerlude.catalog.trackTitle
import io.github.ilevs.peerlude.engine.SoulseekEngine
import io.github.ilevs.peerlude.engine.SoulseekStalledException
import io.github.ilevs.peerlude.engine.TorrentEngine
import io.github.ilevs.peerlude.engine.cachedHashes
import io.github.ilevs.peerlude.engine.downloadedBytes
import io.github.ilevs.peerlude.engine.login
import io.github.ilevs.peerlude.engine.parseSoulseekUri
import io.github.ilevs.peerlude.engine.parseTorrentUri
import io.github.ilevs.peerlude.engine.toUri
import io.github.ilevs.peerlude.library.CachedAlbum
import io.github.ilevs.peerlude.library.albumKey
import io.github.ilevs.peerlude.library.at
import io.github.ilevs.peerlude.library.cacheLimitBytes
import io.github.ilevs.peerlude.library.cachedTracks
import io.github.ilevs.peerlude.library.evict
import io.github.ilevs.peerlude.library.folders
import io.github.ilevs.peerlude.library.pinnedKeys
import io.github.ilevs.peerlude.library.playCached
import io.github.ilevs.peerlude.library.toVibeTrack
import io.github.ilevs.peerlude.library.unlessOpening
import io.github.ilevs.peerlude.playback.ALBUM_ID
import io.github.ilevs.peerlude.playback.Crossfader
import io.github.ilevs.peerlude.playback.KARAOKE_DIR
import io.github.ilevs.peerlude.playback.Karaoke
import io.github.ilevs.peerlude.playback.KaraokeState
import io.github.ilevs.peerlude.playback.LoudnessMeter
import io.github.ilevs.peerlude.playback.MeteredRenderers
import io.github.ilevs.peerlude.playback.SoulseekDataSource
import io.github.ilevs.peerlude.playback.StreamController
import io.github.ilevs.peerlude.playback.TorrentDataSource
import io.github.ilevs.peerlude.playback.Waveforms
import io.github.ilevs.peerlude.playback.probeKaraoke
import io.github.ilevs.peerlude.search.AllSources
import io.github.ilevs.peerlude.search.Cardigann
import io.github.ilevs.peerlude.search.InternetArchive
import io.github.ilevs.peerlude.search.Knaben
import io.github.ilevs.peerlude.search.NnmClub
import io.github.ilevs.peerlude.search.ProxySettings
import io.github.ilevs.peerlude.search.Rutor
import io.github.ilevs.peerlude.search.SearchController
import io.github.ilevs.peerlude.search.TorrentsCsv
import io.github.ilevs.peerlude.search.fetchBestTrackers
import io.github.ilevs.peerlude.search.parseTrackerList
import io.github.ilevs.peerlude.search.trackerHttpClient
import io.github.ilevs.peerlude.ui.album
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.Inet6Address
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock

// Start playing after half a second of audio; keep up to two minutes decoded ahead,
// the file is on disk anyway. Tune with the startup numbers from the stream screen.
private const val MIN_BUFFER_MS = 15_000
private const val CONNECT_S = 5L
private const val LYRICS_READ_S = 30L
private const val CARDIGANN = "cardigann"

// OkHttp 4 tries an address family to its end: a dead IPv6 route (a VPN, CI's MusicBrainz) held each call the whole
// connect timeout before IPv4.
private val ipv4First =
    object : Dns {
        override fun lookup(hostname: String) = Dns.SYSTEM.lookup(hostname).sortedBy { it is Inet6Address }
    }
private val CATALOG_HOSTS = listOf("musicbrainz.org", "itunes.apple.com", "api.deezer.com", "api.discogs.com")
private const val MAX_BUFFER_MS = 120_000
private const val START_BUFFER_MS = 500
private const val REBUFFER_MS = 1_000

/** Everything that lives as long as the app. Created on the main thread. */
@OptIn(UnstableApi::class)
class AppGraph(
    context: Context,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    val settings = SettingsStore(context)

    private val storage = context.getExternalFilesDir(null) ?: context.filesDir

    val engine =
        TorrentEngine(File(storage, "torrent"), keep = settings.load().keepFile(settings.played)) { ref ->
            // On the main thread, so two files finishing at once do not overwrite each other.
            scope.launch { settings.done += ref.toUri() }
        }

    private val soulseek = SoulseekEngine(File(storage, "soulseek"))

    // The phone's player and the TV's HTTP server read tracks through the same sources.
    private val mediaSources = SoulseekDataSource.Factory(soulseek, TorrentDataSource.Factory(engine))

    // The loudness of what the main player plays, for the full player's glow.
    private val meter = LoudnessMeter()

    val scope = MainScope()

    // The karaoke for a TV: video the phone renders from the lyrics and the mix it plays.
    private val karaokeVideo = KaraokeVideo()

    /** The phone's mic, sent to a TV running Peerlude. */
    val mic = PhoneMic(context)

    /** The sound the player makes and the mic, to a TV running Peerlude, with the scene the karaoke video draws. */
    val tvSender = TvSender({ karaokeVideo.scene }, mic, SystemClock::elapsedRealtime)

    // A seek flushes the player's audio, so the karaoke switch applies at once. 1 ms on: a seek to the very
    // position the player holds (paused, or waiting for audio) does nothing, so nothing would flush.
    val karaoke =
        Karaoke(File(context.filesDir, KARAOKE_DIR), OkHttpClient(), scope, io, { probeKaraoke(context, it) }) {
            player.seekTo(player.currentPosition + 1)
        }

    // The full player's seek bar draws the playing track's waveform.
    private val waveforms = Waveforms(engine, soulseek, File(context.cacheDir, "waveforms"))

    val player: ExoPlayer =
        playerBuilder(context)
            .setRenderersFactory(MeteredRenderers(context, meter, karaoke.processor, karaokeVideo, tvSender))
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

    // Plays the tail of the track that fades out; the audio focus and the session stay with [player].
    private val fader = playerBuilder(context, handleAudioFocus = false).build()

    // Opens read, eviction writes: an album never goes while one opens.
    private val openLock = ReentrantReadWriteLock()

    init {
        scope.launch(io) {
            val start = settings.load()
            // shortcut: every Soulseek file counts as played (a lost race leaves a .part too); track them apart
            // if those parts grow big.
            if (!start.cachePlayed) {
                soulseek.dir
                    .listFiles()
                    .orEmpty()
                    .forEach { it.deleteRecursively() }
            }
            engine.setSeeding(start.seeding)
            evictCache(emptySet())
        }
    }

    val stream =
        StreamController(engine, soulseek, settings, player, scope, io, meter, openLock, waveforms, onShown = { shown ->
            val keep = setOfNotNull(shown, playingKey())
            scope.launch(io) { evictCache(keep) }
        })

    init {
        Crossfader(player, fader, seconds = { settings.load().crossfadeSeconds }, scope)
        // The owner's rule: the next track plays with the voice; a repeat of the same track keeps the karaoke.
        player.addListener(
            object : Player.Listener {
                override fun onMediaItemTransition(
                    mediaItem: MediaItem?,
                    reason: Int,
                ) {
                    if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) karaoke.setOn(false)
                }
            },
        )
    }

    private var trackerClient: Pair<ProxySettings?, OkHttpClient>? = null

    private val sources =
        AllSources(
            listOf(Rutor(client = ::trackerClient), TorrentsCsv(client = ::trackerClient)),
            // Knaben stays a fallback: as a main source it outranked Rutor with a one-file image+cue live release.
            // The trackers of the bundled Jackett definitions join it until they are measured against the main ones.
            fallback =
                listOf(Knaben(client = ::trackerClient), NnmClub(client = ::trackerClient)) +
                    cardigann(context.assets, ::trackerClient),
        )

    init {
        LocalNetwork.watch(context.getSystemService(ConnectivityManager::class.java))
        // The open trackers: the built-in list, then the cached one, then a fresh one from ngosang's mirrors.
        scope.launch(io) {
            val cache = File(storage, "trackers_best.txt")
            runCatching { parseTrackerList(cache.readText()) }.getOrNull()?.let { engine.openTrackers = it }
            fetchBestTrackers(trackerClient())?.let { fresh ->
                engine.openTrackers = fresh
                cache.writeText(fresh.joinToString("\n"))
            }
        }
    }

    val cast =
        CastController(
            player,
            MediaServer(karaokeVideo::serve) { uri, position -> openMedia(mediaSources, uri, position) },
            Discovery(
                context.getSystemService(NsdManager::class.java),
                OkHttpClient.Builder().socketFactory(LocalNetwork.sockets).build(),
                io,
                tvSender,
            ) { tvName },
            scope,
            KaraokeCast(
                karaokeVideo,
                karaoke.state
                    .map { it != KaraokeState.Off && it !is KaraokeState.Failed }
                    .stateIn(scope, SharingStarted.Eagerly, false),
                ::karaokeLyrics,
            ),
        )

    @Volatile
    private var tvName: String? = null

    /** On a TV: plays what a phone streams to it, the singer's voice included; null elsewhere. */
    val tvReceiver =
        TvReceiver(::AndroidSpeaker) {
            // The phone's sound takes over: the TV's own track stops.
            scope.launch { player.pause() }
        }.takeIf { context.resources.configuration.uiMode and UI_MODE_TYPE_MASK == UI_MODE_TYPE_TELEVISION }
            ?.also { receiver ->
                val name =
                    Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL
                announceTv(context.getSystemService(NsdManager::class.java), name, receiver.start()) { tvName = it }
            }

    val search = SearchController(sources, soulseek, engine, settings, scope, io)

    // The catalog is not blocked anywhere, so it goes direct, without the tracker proxy.
    private val catalogClient =
        OkHttpClient
            .Builder()
            .dns(ipv4First)
            .connectTimeout(CONNECT_S, TimeUnit.SECONDS)
            .build()
    private val musicBrainz = MusicBrainz(catalogClient)
    private val itunes = ITunes(catalogClient)
    private val deezer = Deezer(catalogClient)
    private val discogs = Discogs(catalogClient)
    val catalog =
        CatalogController(
            listOf(
                // Its retries no longer hold the other catalogs' rows back; its years tell albums apart.
                "MusicBrainz" to musicBrainz::searchAlbums,
                "iTunes" to itunes::searchAlbums,
                "Deezer" to deezer::searchAlbums,
                "Discogs" to discogs::searchAlbums,
            ),
            sources,
            stream,
            settings,
            scope,
            io,
            tracklist = Tracklists(musicBrainz, itunes, deezer, discogs)::of,
            findTracks = deezer::searchTracks,
            seen = SeenIndex(context.getSharedPreferences("seen", Context.MODE_PRIVATE)),
            // Through the tracker proxy, as the trackers' searches.
            // shortcut: the player streams its files direct; route them through the proxy too if archive.org is
            // ever blocked where users are.
            archive = InternetArchive(::trackerClient),
        )

    // lrclib.net's search takes over 10 s at times; the lyrics came too late or never.
    val lyrics = LrcLib(catalogClient.newBuilder().readTimeout(LYRICS_READ_S, TimeUnit.SECONDS).build())

    val recs =
        RecommendController(
            DeezerArtists(catalogClient),
            context.getSharedPreferences("recommendations", Context.MODE_PRIVATE),
            scope,
            io,
        )

    val vibe =
        VibeController(
            recs,
            catalog,
            stream,
            context.getSharedPreferences("vibe", Context.MODE_PRIVATE),
            scope,
            io,
            localTracks = {
                settings.cachedTracks(engine).map { cached ->
                    val track = cached.toVibeTrack()
                    LocalTrack(
                        track,
                        cached.file.ref.fileIndex,
                    ) { stream.playCached(cached, track.album.id) }
                }
            },
            online = {
                val network = context.getSystemService(ConnectivityManager::class.java)
                network.getNetworkCapabilities(network.activeNetwork)?.hasCapability(NET_CAPABILITY_INTERNET) == true
            },
            similarArtists = ListenBrainz(catalogClient, musicBrainz)::similarArtists,
        )

    /** Opens the catalogs' connections before a search needs them: TLS through a VPN costs several round trips. */
    fun warmCatalogs() {
        CATALOG_HOSTS.forEach { host ->
            scope.launch(io) {
                val request =
                    Request
                        .Builder()
                        .url("https://$host/")
                        .head()
                        .build()
                runCatching { catalogClient.newCall(request).execute().close() }
            }
        }
    }

    private fun playerBuilder(
        context: Context,
        handleAudioFocus: Boolean = true,
    ) = ExoPlayer
        .Builder(context)
        .setMediaSourceFactory(DefaultMediaSourceFactory(mediaSources).setLoadErrorHandlingPolicy(NoRetryOnStall))
        .setLoadControl(
            DefaultLoadControl
                .Builder()
                .setBufferDurationsMs(MIN_BUFFER_MS, MAX_BUFFER_MS, START_BUFFER_MS, REBUFFER_MS)
                .build(),
        ).setAudioAttributes(
            AudioAttributes
                .Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build(),
            handleAudioFocus,
        )

    // The artist of [item]'s catalog album and the track's synced lyrics, for the karaoke on a TV.
    private suspend fun karaokeLyrics(item: MediaItem): Pair<String, Lyrics?> {
        val artist =
            catalog.state.value
                .album(item.mediaMetadata.extras?.getString(ALBUM_ID))
                ?.artist
                // My vibe and the history play albums the catalog has not loaded this time.
                ?: item.mediaMetadata.artist
                    ?.toString()
                    .orEmpty()
        val title =
            trackTitle(
                item.mediaMetadata.title
                    ?.toString()
                    .orEmpty(),
                artist,
            )
        // Without times too: the TV then pages through them by the position.
        return artist to withContext(io) { lyrics.find(artist, title, player.duration) }
    }

    /** Logs in to Soulseek at a save of the settings, see [SoulseekEngine.login]. */
    val loginSoulseek: suspend (UserSettings) -> String? = { user ->
        withContext(io) { soulseek.login(user.soulseekLogin.trim(), user.soulseekPassword, user.seeding) }
    }

    /** Bytes of downloaded audio on the device, torrents and Soulseek. */
    suspend fun cacheBytes(): Long =
        withContext(io) {
            listOf(engine.downloadsDir, soulseek.dir).sumOf { dir ->
                dir.walk().filter { it.isFile }.sumOf { it.length() }
            }
        }

    /** Deletes the downloaded audio, except the track playing and the rest of its album. */
    suspend fun clearCache() {
        val playing = player.currentMediaItem?.mediaId
        withContext(io) {
            remove(engine.cachedHashes - setOfNotNull(playing?.let(::parseTorrentUri)?.hash))
            soulseek.clear(playing?.let(::parseSoulseekUri)?.let(soulseek::target))
        }
    }

    // Main thread only: the player lives there.
    private fun playingKey(): String? = player.currentMediaItem?.mediaId?.let(soulseek::albumKey)

    /**
     * Deletes the least used albums, torrents and Soulseek folders, over the cache limit; [keep], the last played,
     * the liked albums and any album opening now stay. Blocking.
     */
    private fun evictCache(keep: Set<String>) {
        // Skipped while an album opens: its show runs the eviction again.
        openLock.unlessOpening { evictIdle(keep) }
    }

    private fun evictIdle(keep: Set<String>) {
        val limit = settings.load().cacheLimitBytes() ?: return
        val liked = settings.liked().mapTo(HashSet()) { it.id }
        val kept = keep + setOfNotNull(settings.lastPlayed()?.hash)
        val pinned = pinnedKeys(kept, liked, settings.library(), settings.albumKeys)
        val uses = settings.uses
        val now = System.currentTimeMillis()
        val folders = soulseek.folders
        val sizes =
            engine.cachedHashes.associateWith { engine.downloadedBytes(it) } +
                folders.mapValues { (_, folder) -> folder.walk().filter { it.isFile }.sumOf { it.length() } }
        val albums = sizes.map { (key, bytes) -> CachedAlbum(key, bytes, uses[key]?.at(now) ?: 0.0, key in pinned) }
        val (inSoulseek, torrents) = evict(albums, limit).partition { it in folders }
        remove(torrents)
        inSoulseek.forEach { soulseek.clear(keep = null, under = folders.getValue(it)) }
    }

    // Deletes [hashes] and forgets that their tracks were downloaded. Blocking.
    private fun remove(hashes: Collection<String>) {
        engine.remove(hashes)
        scope.launch { settings.done = settings.done.filterNot { parseTorrentUri(it)?.hash in hashes }.toSet() }
    }

    // One client per proxy setting, so a changed proxy applies to the next request.
    @Synchronized
    internal fun trackerClient(): OkHttpClient {
        val proxy = settings.load().proxy()
        return trackerClient?.takeIf { it.first == proxy }?.second
            ?: trackerHttpClient(proxy).also { trackerClient = proxy to it }
    }
}

// The player retries a failed read four times: after a user sent nothing for two minutes, that kept
// "Loading the track…" up for about nine minutes before the error showed. Asking the same user again does not help.
@OptIn(UnstableApi::class)
private object NoRetryOnStall : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long =
        when (loadErrorInfo.exception) {
            is SoulseekStalledException -> C.TIME_UNSET
            else -> super.getRetryDelayMsFor(loadErrorInfo)
        }
}

// One source per Jackett definition in assets/cardigann: a new public tracker is one more file there.
internal fun cardigann(
    assets: AssetManager,
    client: () -> OkHttpClient,
) = assets.list(CARDIGANN).orEmpty().filter { it.endsWith(".yml") }.map { file ->
    Cardigann({ assets.open("$CARDIGANN/$file").bufferedReader().use { it.readText() } }, client)
}
