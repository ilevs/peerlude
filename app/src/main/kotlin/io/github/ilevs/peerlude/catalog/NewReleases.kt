package io.github.ilevs.peerlude.catalog

/** Each release dated by its full day ("2026-10-03") in [Album.year], so the newest sort first. */
internal fun parseArtistAlbums(
    json: String,
    artist: String,
): List<Album> =
    deezerData(json).filter { it.optString("record_type") != "single" }.map { album ->
        Album(
            id = "deezer:${album.getLong("id")}",
            title = storeTitle(album.optString("title")),
            artist = artist,
            year = album.optString("release_date"),
            cover = album.optString("cover_medium"),
        )
    }

// The same album as the history spells it: its id comes from another catalog.
private fun Album.key() = normalize(artist) + "|" + normalize(title)

/** The [releases] out [since] (a day as "2026-01-31") or later, the newest first, without what the user [heard]. */
internal fun newReleases(
    releases: List<Album>,
    since: String,
    heard: List<Album>,
): List<Album> {
    val known = heard.map { it.key() }.toSet()
    val ids = heard.map { it.id }.toSet()
    return releases
        .filter { it.year >= since && it.key() !in known && it.id !in ids }
        .sortedByDescending { it.year }
        .distinctBy { it.id }
        .distinctBy { it.key() }
}

/** The [albums] whose artists the user never [heard]: an album of theirs in the history or the likes, once each. */
internal fun unheard(
    albums: List<Album>,
    heard: List<Album>,
): List<Album> {
    val known = heard.map { normalize(it.artist) }.toSet()
    val ids = heard.map { it.id }.toSet()
    return albums
        .filter { normalize(it.artist) !in known && it.id !in ids }
        .distinctBy { it.id }
        .distinctBy { it.key() }
}
