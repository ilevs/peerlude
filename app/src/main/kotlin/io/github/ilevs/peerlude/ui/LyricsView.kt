package io.github.ilevs.peerlude.ui

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import io.github.ilevs.peerlude.R
import io.github.ilevs.peerlude.catalog.CatalogController
import io.github.ilevs.peerlude.catalog.LrcLib
import io.github.ilevs.peerlude.catalog.Lyrics
import io.github.ilevs.peerlude.catalog.currentLine
import io.github.ilevs.peerlude.catalog.trackTitle
import io.github.ilevs.peerlude.playback.StreamController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.logging.Logger
import kotlin.math.abs

// Finer than the player's tick: a sung line lasts a second or two.
private const val LYRICS_TICK_MS = 100L
private const val THIRD = 3
private const val FADE_STEP = 0.3f
private const val MIN_ALPHA = 0.15f

// Shows in logcat under the tag "peerlude"; the emulator check times the lyrics by it.
private val log = Logger.getLogger("peerlude")

/** The playing track's lyrics: loading, found, or missing (none, or no network). */
internal sealed interface LyricsLoad {
    data object Loading : LyricsLoad

    data object Missing : LyricsLoad

    data class Found(
        val lyrics: Lyrics,
    ) : LyricsLoad
}

/** The lyrics of the track playing, fetched once its length is known; [artist] is the catalog album's. */
@Composable
internal fun lyricsState(
    lrclib: LrcLib,
    artist: String,
    playback: Playback,
): State<LyricsLoad> {
    val title = trackTitle(playback.title, artist)
    return produceState<LyricsLoad>(LyricsLoad.Loading, artist, title, playback.durationMs) {
        value = LyricsLoad.Loading
        if (artist.isBlank() || title.isBlank() || playback.durationMs <= 0) return@produceState
        val start = SystemClock.elapsedRealtime()
        val found = runCatching { withContext(Dispatchers.IO) { lrclib.find(artist, title, playback.durationMs) } }
        val ms = SystemClock.elapsedRealtime() - start
        log.info { "lyrics «$artist - $title»: ${found.getOrNull()?.lines?.size ?: found.exceptionOrNull()} in $ms ms" }
        value = found.getOrNull()?.let(LyricsLoad::Found) ?: LyricsLoad.Missing
    }
}

/** The lyrics in the cover's place, in a card with a button that opens them on the whole screen. */
@Composable
internal fun LyricsCard(
    controller: StreamController,
    lyrics: Lyrics,
    onExpand: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceVariant, modifier = modifier) {
        Box {
            val style = MaterialTheme.typography.headlineSmall
            LyricsView(controller, lyrics, style, Modifier.fillMaxSize().padding(horizontal = 16.dp))
            IconButton(onClick = onExpand, modifier = Modifier.align(Alignment.TopEnd)) {
                Icon(painterResource(R.drawable.ic_expand), stringResource(R.string.expand_lyrics))
            }
        }
    }
}

/** The lyrics on the whole screen, with the player bar under them; back or the button returns to the player. */
@Composable
internal fun LyricsScreen(
    controller: StreamController,
    catalog: CatalogController,
    lyrics: Lyrics,
    onCollapse: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onCollapse)
    Column(modifier = modifier.fillMaxSize().padding(16.dp)) {
        FilledTonalIconButton(onClick = onCollapse, modifier = Modifier.align(Alignment.End)) {
            Icon(painterResource(R.drawable.ic_collapse), stringResource(R.string.collapse_lyrics))
        }
        LyricsView(controller, lyrics, MaterialTheme.typography.headlineMedium, Modifier.weight(1f).fillMaxWidth())
        MiniPlayer(controller, catalog, onOpen = onCollapse)
    }
}

/** The lyrics, the line being sung bold and kept in view, the others fading with distance; a tap plays from a line. */
@Composable
internal fun LyricsView(
    controller: StreamController,
    lyrics: Lyrics,
    style: TextStyle,
    modifier: Modifier = Modifier,
) {
    val position by positionState(controller.player)
    LyricLines(lyrics, position, style, controller::seekTo, modifier)
}

/** [lyrics] at [position] ms: the sung line bold and kept in view, the others fading; a tap gives [onLine] its time. */
@Composable
internal fun LyricLines(
    lyrics: Lyrics,
    position: Long,
    style: TextStyle,
    onLine: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val current = if (lyrics.synced) currentLine(lyrics.lines, position) else -1
    val list = rememberLazyListState()
    LaunchedEffect(current) {
        // The sung line a third of the way down, so the next lines show under it.
        if (current >= 0) list.animateScrollToItem(current, -list.layoutInfo.viewportSize.height / THIRD)
    }
    LazyColumn(
        state = list,
        contentPadding = PaddingValues(vertical = 48.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier,
    ) {
        if (!lyrics.synced) {
            item {
                Text(
                    text = stringResource(R.string.lyrics_unsynced),
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        itemsIndexed(lyrics.lines) { index, line ->
            val distance = if (current < 0) 0 else abs(index - current)
            Text(
                text = line.text.ifEmpty { "♪" },
                style = style,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = fade(distance)),
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clickable(enabled = lyrics.synced) { onLine(line.timeMs) },
            )
        }
    }
}

// The sung line in full, each line away from it paler, down to a trace.
private fun fade(distance: Int): Float = (1f - FADE_STEP * distance).coerceAtLeast(MIN_ALPHA)

@Composable
private fun positionState(player: Player): State<Long> =
    produceState(player.currentPosition, player) {
        while (true) {
            value = player.currentPosition
            delay(LYRICS_TICK_MS)
        }
    }
