package io.github.ilevs.peerlude.cast

import io.github.ilevs.peerlude.catalog.LyricLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LivePlaylistTest {
    @Test
    fun theTargetDurationCoversEverySegment() {
        val playlist = livePlaylist("k-", listOf(7 to 1_000_000L, 8 to 1_400_000L, 9 to 1_000_000L))
        assertTrue(playlist, "#EXT-X-TARGETDURATION:1\n" in playlist)
        assertTrue(playlist, "#EXT-X-MEDIA-SEQUENCE:7\n" in playlist)
        assertTrue(playlist, "#EXTINF:1.400,\nk-8.ts\n" in playlist)
        assertTrue(livePlaylist("k-", listOf(1 to 2_100_000L)).contains("#EXT-X-TARGETDURATION:2\n"))
    }

    @Test
    fun lyricsWithoutTimesArePagedByThePosition() {
        val lines = List(10) { LyricLine(0, "line $it") }
        assertEquals(0, lineAt(lines, synced = false, positionMs = 0, durationMs = 100_000))
        assertEquals(4, lineAt(lines, synced = false, positionMs = 49_000, durationMs = 100_000))
        assertEquals(9, lineAt(lines, synced = false, positionMs = 120_000, durationMs = 100_000))
        assertEquals(-1, lineAt(lines, synced = false, positionMs = 5_000, durationMs = 0))
        val timed = listOf(LyricLine(1_000, "a"), LyricLine(5_000, "b"))
        assertEquals(-1, lineAt(timed, synced = true, positionMs = 500, durationMs = 100_000))
        assertEquals(1, lineAt(timed, synced = true, positionMs = 6_000, durationMs = 100_000))
    }
}
