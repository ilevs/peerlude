package io.github.ilevs.peerlude.catalog

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

class RecommendationsTest {
    private val kino = Artist(1, "Кино")
    private val aquarium = Artist(2, "Аквариум")
    private val nautilus = Artist(3, "Наутилус Помпилиус")
    private val alisa = Artist(4, "Алиса")
    private val ddt = Artist(5, "ДДТ")

    @Test
    fun findsTheArtistByItsExactName() {
        val server = MockWebServer().apply { start() }
        server.enqueue(MockResponse().setBody(ARTISTS))
        val found = DeezerArtists(OkHttpClient(), server.url("/")).find("кино")
        assertEquals(Artist(1, "Кино", "https://e-cdns/kino.jpg"), found)
        val url = server.takeRequest().requestUrl
        assertEquals("/search/artist", url?.encodedPath)
        assertEquals("кино", url?.queryParameter("q"))
        server.shutdown()
    }

    @Test(expected = IOException::class)
    fun failsOnDeezersErrorAnswer() {
        parseArtists("""{"error":{"type":"Exception","message":"Quota limit exceeded","code":4}}""")
    }

    @Test
    fun keepsArtistsThroughJson() {
        val artists = listOf(Artist(1, "Кино", "https://e-cdns/kino.jpg"))
        assertEquals(artists, parseArtistList(artistsJson(artists)))
    }

    @Test
    fun ranksByTheSeedsAndTheirListsAndLeavesTheSeedsOut() {
        val related =
            mapOf(
                kino.id to listOf(alisa, aquarium, nautilus),
                aquarium.id to listOf(ddt, nautilus, kino),
            )
        // Алиса stands first for the newest seed; Наутилус gains from both seeds and passes ДДТ.
        assertEquals(listOf(alisa, nautilus, ddt), recommend(listOf(kino, aquarium), related))
    }

    @Test
    fun recommendsNothingWithoutSimilarArtists() {
        assertEquals(emptyList<Artist>(), recommend(listOf(kino), emptyMap()))
    }

    @Test
    fun putsSimilarArtistsRightAfterThePickedOne() {
        val poll = listOf(kino, aquarium)
        assertEquals(listOf(kino, alisa, ddt, aquarium), expandAfter(poll, kino, listOf(alisa, aquarium, ddt)))
        assertEquals(listOf(kino, aquarium, nautilus), expandAfter(poll, nautilus, listOf(nautilus)))
    }

    @Test
    fun parsesAlbumsAndEpsButNotSingles() {
        val albums = parseArtistAlbums(RELEASES, "Kino")
        assertEquals(listOf("deezer:2", "deezer:3"), albums.map { it.id })
        assertEquals(Album("deezer:2", "Звезда", "Kino", "2026-10-03", "https://e/2.jpg"), albums[0])
    }

    @Test
    fun newReleasesAreRecentUnheardAndNewestFirst() {
        val old = Album("deezer:1", "Группа крови", "Кино", "1988-01-05")
        val fresh = Album("deezer:2", "Звезда", "Кино", "2026-10-03")
        val newer = Album("deezer:3", "Лето", "ДДТ", "2026-11-20")
        // Heard under another catalog's id and spelling.
        val heard = listOf(Album("mb-9", "ЛЕТО", "ддт", "2026"))
        val all = listOf(old, fresh, fresh.copy(artist = "Цой"), newer)
        assertEquals(listOf(newer, fresh), newReleases(all, "2025-11-30", emptyList()))
        assertEquals(listOf(fresh), newReleases(listOf(old, fresh, newer, fresh), "2025-11-30", heard))
    }

    @Test
    fun unheardLeavesOutArtistsInTheHistoryAndDuplicates() {
        val a = Album("deezer:1", "Blood", "Кино", "")
        val b = Album("deezer:2", "Animals", "Pink Floyd", "")
        val shared = b.copy(artist = "Roger Waters")
        assertEquals(listOf(b), unheard(listOf(a, b, shared), listOf(Album("mb", "Другое", "кино", "1990"))))
    }

    private companion object {
        val RELEASES =
            """
            {"data":[
              {"id":1,"title":"Single","record_type":"single","release_date":"2026-11-01","cover_medium":"x"},
              {"id":2,"title":"Звезда","record_type":"album","release_date":"2026-10-03","cover_medium":"https://e/2.jpg"},
              {"id":3,"title":"EP","record_type":"ep","release_date":"2025-01-01","cover_medium":"y"}
            ]}
            """.trimIndent()
        val ARTISTS =
            """
            {"data":[
              {"id":7,"name":"Кино и Немцы","picture_medium":"https://e-cdns/other.jpg"},
              {"id":1,"name":"Кино","picture_medium":"https://e-cdns/kino.jpg"}
            ],"total":2}
            """.trimIndent()
    }
}
