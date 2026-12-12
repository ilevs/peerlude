package io.github.ilevs.peerlude.catalog

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException

/** Album search on deezer.com: free, no key or account. Fresh releases appear there on the day they come out. */
class Deezer(
    private val client: OkHttpClient,
    private val baseUrl: HttpUrl = "https://api.deezer.com/".toHttpUrl(),
) {
    fun searchAlbums(query: String): List<Album> = search(query, albumsFirst = false)

    /** Albums for [query], full albums before singles and EPs of the same name. */
    fun searchAlbumsFirst(query: String): List<Album> = search(query, albumsFirst = true)

    private fun search(
        query: String,
        albumsFirst: Boolean,
    ): List<Album> {
        val url =
            baseUrl
                .newBuilder()
                .addPathSegments("search/album")
                .addQueryParameter("q", query)
                .addQueryParameter("limit", PAGE_SIZE)
                .build()
        return parseDeezerAlbums(getText(client, url, "Deezer"), albumsFirst)
    }

    /** Tracks named in [query], each with the album that holds it. */
    fun searchTracks(query: String): List<FoundTrack> {
        val url =
            baseUrl
                .newBuilder()
                .addPathSegments("search/track")
                .addQueryParameter("q", query)
                .addQueryParameter("limit", PAGE_SIZE)
                .build()
        return parseDeezerFoundTracks(getText(client, url, "Deezer"))
    }

    /** The track names of Deezer's album [id], in order. */
    fun tracks(id: String): List<String> {
        val url =
            baseUrl
                .newBuilder()
                .addPathSegments("album/$id/tracks")
                .addQueryParameter("limit", MAX_TRACKS)
                .build()
        return parseDeezerTracks(getText(client, url, "Deezer"))
    }
}

/** Album search in the iTunes Store (Apple Music's catalog): free, no key or account. */
class ITunes(
    private val client: OkHttpClient,
    private val baseUrl: HttpUrl = "https://itunes.apple.com/".toHttpUrl(),
) {
    fun searchAlbums(query: String): List<Album> {
        val url =
            baseUrl
                .newBuilder()
                .addPathSegment("search")
                .addQueryParameter("term", query)
                // The default US store listed 6 of 17 albums of the coverage set, missing most Russian ones.
                .addQueryParameter("country", "RU")
                .addQueryParameter("media", "music")
                .addQueryParameter("entity", "album")
                .addQueryParameter("limit", PAGE_SIZE)
                .build()
        return parseITunesAlbums(getText(client, url, "iTunes"))
    }

    /** The track names of the store's album [id], in order. */
    fun tracks(id: String): List<String> {
        val url =
            baseUrl
                .newBuilder()
                .addPathSegment("lookup")
                .addQueryParameter("id", id)
                .addQueryParameter("country", "RU")
                .addQueryParameter("entity", "song")
                .addQueryParameter("limit", MAX_TRACKS)
                .build()
        return parseITunesTracks(getText(client, url, "iTunes"))
    }
}

/**
 * Album search on discogs.com: no key or account, about 25 requests a minute. It knows the underground best
 * (13 of 14 albums of the 2026-11-29 underground set, against 6 on MusicBrainz).
 */
class Discogs(
    private val client: OkHttpClient,
    private val baseUrl: HttpUrl = "https://api.discogs.com/".toHttpUrl(),
) {
    fun searchAlbums(query: String): List<Album> {
        val url =
            baseUrl
                .newBuilder()
                .addPathSegments("database/search")
                .addQueryParameter("q", query)
                .addQueryParameter("type", "master")
                .addQueryParameter("per_page", PAGE_SIZE)
                .build()
        return parseDiscogsAlbums(getText(client, url, "Discogs"))
    }

    /** The track names of the master release [id], in order. */
    fun tracks(id: String): List<String> =
        parseDiscogsTracks(getText(client, baseUrl.newBuilder().addPathSegments("masters/$id").build(), "Discogs"))
}

private const val MAX_TRACKS = "200"

/** A track the catalog found, with the album to open for it. */
data class FoundTrack(
    val title: String,
    val album: Album,
)

internal fun parseDeezerFoundTracks(json: String): List<FoundTrack> {
    val root = JSONObject(json)
    root.optJSONObject("error")?.let { throw IOException("Deezer: ${it.optString("message")}") }
    val data = root.getJSONArray("data")
    return (0 until data.length()).map(data::getJSONObject).mapNotNull { track ->
        val album = track.optJSONObject("album") ?: return@mapNotNull null
        FoundTrack(
            // The same name the album's track list has, so the tap finds the track among the album's files.
            title = track.optString("title"),
            album =
                Album(
                    id = "deezer:${album.getLong("id")}",
                    title = storeTitle(album.optString("title")),
                    artist = track.optJSONObject("artist")?.optString("name").orEmpty(),
                    year = "",
                    cover = album.optString("cover_medium"),
                ),
        )
    }
}

internal fun parseDeezerTracks(json: String): List<String> {
    val root = JSONObject(json)
    root.optJSONObject("error")?.let { throw IOException("Deezer: ${it.optString("message")}") }
    val data = root.getJSONArray("data")
    return (0 until data.length())
        .map(data::getJSONObject)
        .sortedWith(compareBy({ it.optInt("disk_number") }, { it.optInt("track_position") }))
        .map { it.optString("title") }
}

internal fun parseITunesTracks(json: String): List<String> {
    val results = JSONObject(json).getJSONArray("results")
    return (0 until results.length())
        .map(results::getJSONObject)
        .filter { it.optString("wrapperType") == "track" }
        .sortedWith(compareBy({ it.optInt("discNumber") }, { it.optInt("trackNumber") }))
        .map { it.optString("trackName") }
}

// A master's tracklist also holds headings ("Side A"). A suite is one index track over its parts, and releases
// name the file after it: "Shine On You Crazy Diamond" was missing from Wish You Were Here (CI, 2026-11-29).
internal fun parseDiscogsTracks(json: String): List<String> {
    val tracks = JSONObject(json).optJSONArray("tracklist") ?: return emptyList()
    return (0 until tracks.length())
        .map(tracks::getJSONObject)
        .filter { it.optString("type_", "track") != "heading" }
        .map { it.optString("title") }
}

// Discogs tells same-named artists apart as "Burial (2)".
private val ArtistNumber = Regex("""\s\(\d+\)$""")

internal fun parseDiscogsAlbums(json: String): List<Album> {
    val results = JSONObject(json).optJSONArray("results") ?: return emptyList()
    return (0 until results.length()).map(results::getJSONObject).map { master ->
        // "Artist - Album"; the album's own name may hold " - " too.
        val parts = master.optString("title").split(" - ", limit = 2)
        val artist = parts[0]
        val title = parts.getOrElse(1) { artist }
        Album(
            id = "discogs:${master.getLong("id")}",
            title = storeTitle(title),
            artist = artist.replace(ArtistNumber, ""),
            year = master.optString("year"),
            cover = master.optString("cover_image"),
        )
    }
}

/**
 * The albums of all catalogs in one list: the first of each, then the second of each, and so on, so one catalog's
 * tributes and compilations do not push another's album off the screen. An album that several have is shown once,
 * where the first of them stands.
 */
internal fun mergeAlbums(catalogs: List<List<Album>>): List<Album> =
    (0 until (catalogs.maxOfOrNull { it.size } ?: 0))
        .flatMap { i -> catalogs.mapNotNull { it.getOrNull(i) } }
        .groupBy { normalize(it.artist) + "|" + normalize(it.title) }
        // Deezer gives no year and iTunes may give a reissue's; the user tells albums apart by the first release's.
        .values
        .map { same ->
            val years = same.map { it.year }.filter(String::isNotEmpty)
            same[0].copy(year = years.minOrNull().orEmpty())
        }.distinctBy { it.id }

internal fun parseDeezerAlbums(
    json: String,
    albumsFirst: Boolean = false,
): List<Album> {
    val root = JSONObject(json)
    // Deezer answers its errors, such as too many requests, with HTTP 200.
    root.optJSONObject("error")?.let { throw IOException("Deezer: ${it.optString("message")}") }
    val data = root.getJSONArray("data")
    val found = (0 until data.length()).map(data::getJSONObject)
    val ordered = if (albumsFirst) found.sortedByDescending { it.optString("record_type") == "album" } else found
    return ordered.map { album ->
        Album(
            id = "deezer:${album.getLong("id")}",
            title = storeTitle(album.optString("title")),
            artist = album.optJSONObject("artist")?.optString("name").orEmpty(),
            year = "",
            cover = album.optString("cover_medium"),
        )
    }
}

internal fun parseITunesAlbums(json: String): List<Album> {
    val results = JSONObject(json).getJSONArray("results")
    return (0 until results.length()).map { i ->
        val album = results.getJSONObject(i)
        Album(
            id = "itunes:${album.getLong("collectionId")}",
            title = storeTitle(album.optString("collectionName")),
            artist = album.optString("artistName"),
            year = album.optString("releaseDate").take(YEAR_LENGTH),
            cover = album.optString("artworkUrl100").replace("100x100", "250x250"),
        )
    }
}

// shortcut: also drops a trailing bracket that is part of the name itself; fine until such an album fails to play.
private val Edition = Regex("""(\s*(\([^()]*\)|\[[^\[\]]*]|\s-\s(EP|Single)))+$""")

/**
 * The album's name without the store's "(Remastered 2011)", "[Deluxe Edition]", " - EP" or " - Single":
 * tracker releases rarely carry them, and the release search looks for the name as it is.
 */
internal fun storeTitle(title: String): String = title.replace(Edition, "").ifEmpty { title }

internal fun getText(
    client: OkHttpClient,
    url: HttpUrl,
    name: String,
): String =
    try {
        client
            .newCall(
                Request
                    .Builder()
                    .url(url)
                    .header("User-Agent", USER_AGENT)
                    .build(),
            ).execute()
            .use { response ->
                if (!response.isSuccessful) throw IOException("$name: HTTP ${response.code}")
                checkNotNull(response.body).string()
            }
    } catch (e: IOException) {
        // Network errors such as "timeout" say nothing about where they came from.
        if (e.message.orEmpty().startsWith(name)) throw e
        throw IOException("$name: ${e.message ?: e}", e)
    }
