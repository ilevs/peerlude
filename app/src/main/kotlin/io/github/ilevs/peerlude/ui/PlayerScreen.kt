package io.github.ilevs.peerlude.ui

import android.content.res.Configuration
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.ilevs.peerlude.LikedTrack
import io.github.ilevs.peerlude.R
import io.github.ilevs.peerlude.cast.CastController
import io.github.ilevs.peerlude.catalog.CatalogController
import io.github.ilevs.peerlude.catalog.LrcLib
import io.github.ilevs.peerlude.playback.Karaoke
import io.github.ilevs.peerlude.playback.StreamController
import io.github.ilevs.peerlude.playback.UNKNOWN_BAR
import io.github.ilevs.peerlude.playback.WAVEFORM_BARS

// The cover's share of its square; the glow shows in the rest.
private const val COVER_PART = 0.82f

// A waveform bar's share of its slot, and how faint the bars not played yet, and not downloaded yet, are.
private const val BAR_PART = 0.6f
private const val REST_ALPHA = 0.35f
private const val UNKNOWN_ALPHA = 0.15f
private const val GROW_MS = 600

/**
 * The player opened from the bar: a big cover, the track, its album's heart, seeking, previous and next, casting, and
 * [content] beside the cast button.
 */
@Composable
fun PlayerScreen(
    controller: StreamController,
    catalog: CatalogController,
    cast: CastController,
    lrclib: LrcLib,
    karaoke: Karaoke,
    onClose: () -> Unit,
    onAlbum: () -> Unit,
    onArtist: (String) -> Unit,
    onDislike: (artist: String, title: String) -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val playback by playbackState(controller)
    val catalogState by catalog.state.collectAsState()
    val album = catalogState.album(playback.albumId)
    var showLyrics by rememberSaveable { mutableStateOf(false) }
    // Fetched as the player opens, so the lyrics button shows them at once.
    val load by lyricsState(lrclib, playback.artistOf(album), playback)
    // No lyrics (yet) keeps the cover and greys the button out instead of a "not found" card.
    val lyrics = (load as? LyricsLoad.Found)?.lyrics
    // While a TV plays, the lyrics button shows them there too.
    val onLyrics = { show: Boolean -> showLyrics = show.also { cast.lyricsOnTv.value = it } }
    var fullLyrics by rememberSaveable { mutableStateOf(false) }
    if (fullLyrics && lyrics != null) {
        LyricsScreen(controller, catalog, lyrics, onCollapse = { fullLyrics = false }, modifier = modifier)
        return
    }
    val controls = @Composable { controlsModifier: Modifier ->
        PlayerControls(
            controller,
            catalog,
            karaoke,
            playback,
            onArtist,
            onDislike,
            showLyrics,
            lyrics != null,
            onLyrics,
            controlsModifier,
        )
    }
    Column(modifier = modifier.fillMaxSize().padding(16.dp)) {
        PlayerHeader(playback.queueTitle, album?.title ?: playback.albumTitle, cast, onClose, onAlbum, content)
        // Landscape head units are short: the cover goes beside the controls instead of above them.
        if (LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(24.dp),
                modifier = Modifier.weight(1f).padding(top = 8.dp),
            ) {
                if (showLyrics && lyrics != null) {
                    LyricsCard(controller, lyrics, { fullLyrics = true }, Modifier.fillMaxHeight().aspectRatio(1f))
                } else {
                    PlayerCover(controller, playback, Modifier.fillMaxHeight())
                }
                controls(Modifier.weight(1f))
            }
        } else {
            Column(
                verticalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterVertically),
                modifier = Modifier.weight(1f),
            ) {
                // The cover takes what the controls leave, so a short phone still shows them all.
                Box(modifier = Modifier.weight(1f, fill = false), contentAlignment = Alignment.Center) {
                    if (showLyrics && lyrics != null) {
                        LyricsCard(controller, lyrics, { fullLyrics = true }, Modifier.aspectRatio(1f))
                    } else {
                        PlayerCover(controller, playback)
                    }
                }
                controls(Modifier.fillMaxWidth())
            }
        }
    }
}

/**
 * Collapse, the album's title that opens its track list, and where it plays: this device or a TV. A library tab's
 * [queue] is named instead, and a tap on it goes back to that tab.
 */
@Composable
private fun PlayerHeader(
    queue: String?,
    albumTitle: String?,
    cast: CastController,
    onClose: () -> Unit,
    onAlbum: () -> Unit,
    content: @Composable () -> Unit,
) {
    val onTitle = if (queue != null) onClose else onAlbum
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onClose) {
            Icon(Icons.Filled.KeyboardArrowDown, stringResource(R.string.close_player))
        }
        Text(
            text = queue ?: stringResource(R.string.player_album, albumTitle.orEmpty()),
            style = MaterialTheme.typography.titleSmall,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            // A tap opens the album's track list.
            modifier = Modifier.weight(1f).clickable(onClick = onTitle).padding(vertical = 12.dp),
        )
        content()
        CastButton(cast)
    }
}

/** The cover, a little inside its square, over a glow in its colours that pulses with the music. */
@Composable
private fun PlayerCover(
    controller: StreamController,
    playback: Playback,
    modifier: Modifier = Modifier,
) {
    AmbientGlow(playback.coverUrl, controller.meter, playback.isPlaying, modifier.aspectRatio(1f)) {
        playback.coverUrl?.let { Cover(it, Modifier.fillMaxSize(COVER_PART).clip(MaterialTheme.shapes.medium)) }
    }
}

/** The track and its artist with sharing, seeking, the buttons with the album's heart, play modes, karaoke. */
@Composable
private fun PlayerControls(
    controller: StreamController,
    catalog: CatalogController,
    karaoke: Karaoke,
    playback: Playback,
    onArtist: (String) -> Unit,
    onDislike: (artist: String, title: String) -> Unit,
    showLyrics: Boolean,
    hasLyrics: Boolean,
    onLyrics: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val catalogState by catalog.state.collectAsState()
    val album = catalogState.album(playback.albumId)
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = playback.title,
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = playback.artistOf(album),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    // The artist's page; for several artists the catalog names the album's main one here.
                    modifier = Modifier.clickable(enabled = album != null) { album?.let { onArtist(it.artist) } },
                )
            }
            ShareButton(controller)
        }
        Seek(controller, playback)
        val dislike = { onDislike(playback.artistOf(album), playback.title) }
        Transport(controller, playback, album?.let { LikedTrack(it, playback.title) }, catalog, dislike)
        PlayModes(controller.player, karaoke, showLyrics && hasLyrics, hasLyrics, onLyrics)
        KaraokePanel(karaoke)
    }
}

/** The seek bar over the playing track's waveform, which shows once the track is all on disk. */
@OptIn(ExperimentalMaterial3Api::class) // Slider's track slot
@Composable
private fun Seek(
    controller: StreamController,
    playback: Playback,
) {
    var dragFraction by remember { mutableFloatStateOf(-1f) }
    val position = positionText(playback)
    val bars by produceState<FloatArray?>(null, playback.mediaId) {
        playback.mediaId?.let { id -> controller.waveforms?.of(id)?.collect { value = it } }
    }
    Column {
        Slider(
            value = if (dragFraction >= 0f) dragFraction else playback.fraction,
            onValueChange = { dragFraction = it },
            onValueChangeFinished = {
                controller.seekTo((dragFraction * playback.durationMs).toLong())
                dragFraction = -1f
            },
            enabled = playback.durationMs > 0,
            modifier = Modifier.semantics { contentDescription = position },
            track = { Waveform(bars, it.value) },
        )
        Row {
            val small = MaterialTheme.typography.bodySmall
            if (playback.isBuffering) {
                Text(text = bufferingText(controller), style = small, modifier = Modifier.weight(1f))
            } else {
                Text(text = formatTime(playback.positionMs), style = small, modifier = Modifier.weight(1f))
            }
            Text(text = formatTime(playback.durationMs), style = small)
        }
    }
}

/**
 * The track's loudness as bars, those up to [played] (0 to 1) in the accent colour. The parts not downloaded yet,
 * and the whole track until its first bars are known, are faint dots.
 */
@Composable
private fun Waveform(
    bars: FloatArray?,
    played: Float,
) {
    val playedColor = MaterialTheme.colorScheme.primary
    val restColor = MaterialTheme.colorScheme.onSurface.copy(alpha = REST_ALPHA)
    val unknownColor = MaterialTheme.colorScheme.onSurface.copy(alpha = UNKNOWN_ALPHA)
    // A bar grows out of its dot when its part comes in, and moves smoothly when a louder part rescales the rest.
    val levels = List(WAVEFORM_BARS) { animateFloatAsState(bars?.getOrNull(it) ?: UNKNOWN_BAR, tween(GROW_MS)) }
    Canvas(modifier = Modifier.fillMaxWidth().height(48.dp)) {
        val step = size.width / WAVEFORM_BARS
        val width = step * BAR_PART
        repeat(WAVEFORM_BARS) { bar ->
            val isKnown = (bars?.getOrNull(bar) ?: UNKNOWN_BAR) != UNKNOWN_BAR
            val height = maxOf(width, size.height * levels[bar].value)
            val x = step * bar + step / 2
            drawLine(
                color =
                    when {
                        x <= size.width * played -> playedColor
                        isKnown -> restColor
                        else -> unknownColor
                    },
                start = Offset(x, center.y - height / 2),
                end = Offset(x, center.y + height / 2),
                strokeWidth = width,
                cap = StrokeCap.Round,
            )
        }
    }
}

@Composable
private fun Transport(
    controller: StreamController,
    playback: Playback,
    track: LikedTrack?,
    catalog: CatalogController,
    onDislike: () -> Unit,
) {
    val player = controller.player
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = Modifier.fillMaxWidth(),
    ) {
        DislikeButton(player, onDislike)
        IconButton(onClick = player::seekToPreviousMediaItem, modifier = Modifier.size(56.dp)) {
            Icon(painterResource(R.drawable.ic_previous), stringResource(R.string.previous))
        }
        val focus = remember { FocusRequester() }
        val tv = isTv()
        // On a TV the player opens with the remote on pause, so OK pauses at once, as in other TV players.
        LaunchedEffect(tv) { if (tv) focus.requestFocus() }
        PlayPauseButton(player, playback.isPlaying, Modifier.size(72.dp).focusRequester(focus))
        val next = { controller.skip?.invoke() ?: player.seekToNextMediaItem() }
        IconButton(onClick = next, modifier = Modifier.size(56.dp)) {
            Icon(painterResource(R.drawable.ic_next), stringResource(R.string.next))
        }
        // The heart's place stays when the track has no catalog album, so the buttons do not shift.
        Box(modifier = Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            track?.let { TrackLikeButton(it, catalog) }
        }
    }
}
