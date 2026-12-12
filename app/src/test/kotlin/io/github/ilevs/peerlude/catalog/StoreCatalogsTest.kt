package io.github.ilevs.peerlude.catalog

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class StoreCatalogsTest {
    @Test
    fun searchesDeezer() {
        val server = MockWebServer().apply { start() }
        server.enqueue(MockResponse().setBody(DEEZER))
        val albums = Deezer(OkHttpClient(), server.url("/")).searchAlbums("слава кпсс")
        assertEquals(listOf(Album("deezer:42", "Трудно быть с Богом", "Слава КПСС", "", "https://e/250.jpg")), albums)
        assertEquals("/search/album", server.takeRequest().requestUrl?.encodedPath)
        server.shutdown()
    }

    @Test
    fun failsOnADeezerError() {
        val server = MockWebServer().apply { start() }
        server.enqueue(MockResponse().setBody("""{"error":{"type":"Exception","message":"Quota limit exceeded"}}"""))
        val error = assertThrows(IOException::class.java) { Deezer(OkHttpClient(), server.url("/")).searchAlbums("x") }
        assertEquals("Deezer: Quota limit exceeded", error.message)
        server.shutdown()
    }

    @Test
    fun searchesITunes() {
        val server = MockWebServer().apply { start() }
        server.enqueue(MockResponse().setBody(ITUNES))
        val albums = ITunes(OkHttpClient(), server.url("/")).searchAlbums("pink floyd")
        val dsotm = Album("itunes:7", "The Dark Side of the Moon", "Pink Floyd", "1973", "https://a/250x250bb.jpg")
        assertEquals(listOf(dsotm), albums)
        assertEquals("album", server.takeRequest().requestUrl?.queryParameter("entity"))
        server.shutdown()
    }

    @Test
    fun namesTheAlbumWithoutTheEdition() {
        assertEquals("Discovery", storeTitle("Discovery"))
        assertEquals("OK Computer", storeTitle("OK Computer (Remastered) [Deluxe Edition]"))
        assertEquals("Этажи", storeTitle("Этажи - EP"))
        assertEquals("(What's the Story) Morning Glory?", storeTitle("(What's the Story) Morning Glory?"))
        assertEquals("(Untitled)", storeTitle("(Untitled)"))
    }

    @Test
    fun mergesCatalogsInTurnAndShowsEachAlbumOnce() {
        val mb = listOf(Album("1", "Группа крови", "Кино", "1988"), Album("2", "Tribute", "Разные", ""))
        val itunes = listOf(Album("itunes:3", "Группа Крови", "КИНО", "1988"), Album("itunes:4", "Звезда", "Кино", ""))
        val deezer = listOf(Album("deezer:5", "Чёрный альбом", "Кино", ""))
        assertEquals(listOf("1", "deezer:5", "2", "itunes:4"), mergeAlbums(listOf(mb, itunes, deezer)).map { it.id })
        assertEquals(emptyList<Album>(), mergeAlbums(emptyList()))
        val undated = Album("deezer:6", "The Dark Side of the Moon", "Pink Floyd", "")
        val dated = Album("7", "The Dark Side of the Moon", "Pink Floyd", "1973")
        val reissue = dated.copy(id = "itunes:8", year = "2011")
        val merged = mergeAlbums(listOf(listOf(undated), listOf(reissue), listOf(dated)))
        assertEquals(listOf(undated.copy(year = "1973")), merged)
        // A compilation or collab album kept under a track's artist shares its store id with the album search's row.
        val byTrack = Album("deezer:6", "The Dark Side of the Moon", "Clare Torry", "")
        assertEquals(listOf(undated), mergeAlbums(listOf(listOf(undated), listOf(byTrack))))
    }

    @Test
    fun searchesDiscogs() {
        val server = MockWebServer().apply { start() }
        server.enqueue(MockResponse().setBody(DISCOGS))
        val albums = Discogs(OkHttpClient(), server.url("/")).searchAlbums("burial untrue")
        assertEquals(
            listOf(
                Album("discogs:1234", "Untrue", "Burial", "2007", "https://i.discogs.com/c.jpg"),
                Album("discogs:5", "Live - Paris", "Some Band", ""),
            ),
            albums,
        )
        assertEquals("master", server.takeRequest().requestUrl?.queryParameter("type"))
        server.shutdown()
    }

    @Test
    fun readsEachCatalogsTracksInOrder() {
        val deezer =
            """
            {"data":[{"title":"Wake Me Up (Single Version)","disk_number":1,"track_position":2},
            {"title":"Intro","disk_number":1,"track_position":1},{"title":"Bonus","disk_number":2,"track_position":1}]}
            """.trimIndent()
        assertEquals(listOf("Intro", "Wake Me Up (Single Version)", "Bonus"), parseDeezerTracks(deezer))
        val itunes =
            """
            {"results":[{"wrapperType":"collection","collectionName":"X"},
            {"wrapperType":"track","trackName":"Time","discNumber":1,"trackNumber":4},
            {"wrapperType":"track","trackName":"Breathe","discNumber":1,"trackNumber":2}]}
            """.trimIndent()
        assertEquals(listOf("Breathe", "Time"), parseITunesTracks(itunes))
        val discogs =
            """
            {"tracklist":[{"type_":"heading","title":"Side A"},{"type_":"track","title":"Archangel"},
            {"type_":"index","title":"Shine On","sub_tracks":[{"title":"Part I"}]},{"title":"Near Dark"}]}
            """.trimIndent()
        assertEquals(listOf("Archangel", "Shine On", "Near Dark"), parseDiscogsTracks(discogs))
        val musicBrainz =
            """
            {"releases":[{"media":[{"tracks":[{"title":"Звезда"}]},{"tracks":[{"title":"Кукушка"}]}]}]}
            """.trimIndent()
        assertEquals(listOf("Звезда", "Кукушка"), parseReleaseTracks(musicBrainz))
    }

    @Test
    fun readsDeezersFoundTracksWithTheirAlbums() {
        val json =
            """
            {"data":[{"title":"Money","artist":{"name":"Pink Floyd"},
            "album":{"id":12114240,"title":"The Dark Side of the Moon (Remastered)","cover_medium":"c.jpg"}},
            {"title":"No album"}]}
            """.trimIndent()
        val album = Album("deezer:12114240", "The Dark Side of the Moon", "Pink Floyd", "", "c.jpg")
        assertEquals(listOf(FoundTrack("Money", album)), parseDeezerFoundTracks(json))
    }

    @Test
    fun asksDeezerForTheTracksOfAnotherCatalogsAlbum() {
        val server = MockWebServer().apply { start() }
        server.enqueue(MockResponse().setBody(DEEZER))
        server.enqueue(MockResponse().setBody("""{"data":[{"title":"Звезда","track_position":1}]}"""))
        val client = OkHttpClient()
        val url = server.url("/")
        val tracklists =
            Tracklists(MusicBrainz(client, url), ITunes(client, url), Deezer(client, url), Discogs(client, url))
        val album = Album("mbid", "Трудно быть с Богом", "Слава КПСС", "2016")
        assertEquals(listOf("Звезда"), tracklists.of(album, 0))
        assertEquals("/search/album", server.takeRequest().requestUrl?.encodedPath)
        assertEquals("/album/42/tracks", server.takeRequest().requestUrl?.encodedPath)
        // Fetched once per run.
        assertEquals(listOf("Звезда"), tracklists.of(album, 0))
        assertEquals(2, server.requestCount)
        server.shutdown()
    }

    private companion object {
        val DISCOGS =
            """
            {"pagination":{"page":1},"results":[
            {"id":1234,"title":"Burial (2) - Untrue (Deluxe)","year":"2007",
            "cover_image":"https://i.discogs.com/c.jpg"},
            {"id":5,"title":"Some Band - Live - Paris"}]}
            """.trimIndent()
        val DEEZER =
            """
            {"data":[{"id":42,"title":"Трудно быть с Богом (Deluxe)","cover_medium":"https://e/250.jpg",
            "artist":{"id":1,"name":"Слава КПСС"},"record_type":"album"}],"total":1}
            """.trimIndent()
        val ITUNES =
            """
            {"resultCount":1,"results":[{"wrapperType":"collection","collectionId":7,
            "collectionName":"The Dark Side of the Moon (2011 Remaster)","artistName":"Pink Floyd",
            "releaseDate":"1973-03-01T08:00:00Z","artworkUrl100":"https://a/100x100bb.jpg"}]}
            """.trimIndent()
    }
}
