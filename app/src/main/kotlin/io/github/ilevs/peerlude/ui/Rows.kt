package io.github.ilevs.peerlude.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.ilevs.peerlude.R
import io.github.ilevs.peerlude.catalog.Album
import io.github.ilevs.peerlude.catalog.coverUrl

/** Each artist of [albums] once, the one that came into the library last ([added], millis by name) first. */
internal fun newestArtists(
    albums: List<Album>,
    added: Map<String, Long>,
): List<Album> = albums.distinctBy { it.artist }.sortedByDescending { added[it.artist] ?: 0L }

/** Each artist of [albums] once, by the cover of the first album of theirs, round; a heart likes them. */
internal fun LazyListScope.artistItems(
    albums: List<Album>,
    liked: Set<String>,
    onArtist: (String) -> Unit,
    onLike: (Album) -> Unit,
) {
    items(albums.distinctBy { it.artist }, key = { "artist/${it.artist}" }) { album ->
        TwoLineRow(
            title = album.artist,
            details = stringResource(R.string.artist),
            onClick = { onArtist(album.artist) },
            coverUrl = album.coverUrl,
            coverShape = CircleShape,
        ) {
            ArtistLikeButton(album, album.artist in liked, onLike)
        }
        HorizontalDivider()
    }
}

/** Albums as rows with their hearts, or as a grid of covers [columns] wide (a TV: the heart is on the album's page). */
internal fun LazyListScope.albumItems(
    albums: List<Album>,
    liked: Set<String>,
    onAlbum: (Album) -> Unit,
    onLike: (Album) -> Unit,
    columns: Int = 1,
) {
    val distinct = albums.distinctBy { it.id }
    if (columns > 1) {
        items(distinct.chunked(columns), key = { "row/${it.first().id}" }) { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 4.dp)) {
                row.forEach { album -> AlbumTile(album, onClick = { onAlbum(album) }, modifier = Modifier.weight(1f)) }
                // The last row's covers keep the size of the others.
                repeat(columns - row.size) { Spacer(modifier = Modifier.weight(1f)) }
            }
        }
        return
    }
    items(distinct, key = { it.id }) { album ->
        TwoLineRow(
            title = album.title,
            details = album.details,
            onClick = { onAlbum(album) },
            coverUrl = album.coverUrl,
        ) {
            LikeButton(album, album.id in liked, onLike)
        }
        HorizontalDivider()
    }
}

private val Album.details get() = listOf(artist, year).filter(String::isNotEmpty).joinToString(" · ")

/** A square cover with the album's title, and its artist and year, under it. */
@Composable
internal fun AlbumTile(
    album: Album,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ZoomTile(onClick, modifier) {
        Cover(
            url = album.coverUrl,
            modifier = Modifier.fillMaxWidth().aspectRatio(1f).clip(MaterialTheme.shapes.small),
        )
        Text(album.title, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(
            album.details,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun Header(
    @StringRes text: Int,
) {
    Text(
        text = stringResource(text),
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.padding(vertical = 8.dp),
    )
}

@Composable
internal fun TwoLineRow(
    title: String,
    details: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    coverUrl: String? = null,
    coverShape: Shape = RectangleShape,
    playing: Boolean = false,
    content: @Composable () -> Unit = {},
) {
    val playingNow = stringResource(R.string.playing_now)
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .background(if (playing) MaterialTheme.colorScheme.surfaceContainerHigh else Color.Transparent)
                .semantics { if (playing) stateDescription = playingNow }
                .clickable(onClick = onClick)
                .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (playing) PlayingDot()
        coverUrl?.let { Cover(url = it, modifier = Modifier.size(56.dp).clip(coverShape)) }
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                text = details,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        content()
    }
}

/**
 * A track of a list, numbered. The one [playing] gets a lighter band across the row and the accent dot instead of
 * its number, as in the app ilia showed (2026-11-29). A catalog track with no file yet has no [onClick]: a spinner
 * while the release is [searching], then greyed out.
 */
@Composable
internal fun TrackRow(
    number: Int,
    title: String,
    playing: Boolean,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    searching: Boolean = false,
) {
    // The number tells a screen reader, and the install check, which track of the album this is.
    val description =
        when {
            onClick != null -> stringResource(R.string.track, number, title)
            searching -> stringResource(R.string.track_searching, number, title)
            else -> stringResource(R.string.track_missing, number, title)
        }
    val playingNow = stringResource(R.string.playing_now)
    val colors = MaterialTheme.colorScheme
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .background(if (playing) colors.surfaceContainerHigh else Color.Transparent)
                .semantics {
                    contentDescription = description
                    if (playing) stateDescription = playingNow
                }.then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
                .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Out of the row's text: the install check counts the title's text to tell the track that plays.
        Box(modifier = Modifier.width(24.dp).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
            if (playing) {
                PlayingDot()
            } else {
                Text(
                    text = number.toString(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                )
            }
        }
        Text(
            text = title,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            color = if (onClick == null && !searching) colors.outline else Color.Unspecified,
            modifier = Modifier.weight(1f),
        )
        if (onClick == null && searching) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
    }
}

/** The accent dot that marks the track playing now. */
@Composable
private fun PlayingDot() {
    Box(modifier = Modifier.size(8.dp).background(MaterialTheme.colorScheme.primary, CircleShape))
}
