package io.github.ilevs.peerlude.ui

import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import io.github.ilevs.peerlude.AppGraph
import io.github.ilevs.peerlude.R
import io.github.ilevs.peerlude.catalog.Album

private val RAIL_WIDTH = 80.dp

// Android TV's safe margins: a TV may crop the picture's edges.
private val TvMargins = Modifier.padding(horizontal = 48.dp, vertical = 27.dp)

private enum class Tab(
    @param:StringRes val title: Int,
    val icon: @Composable () -> ImageVector,
) {
    // The home tab, first and opened at launch, with the logo's graph of peers (ilia, 2026-11-30).
    Vibe(R.string.tab_vibe, { ImageVector.vectorResource(R.drawable.ic_vibe) }),
    Search(R.string.tab_search, { Icons.Filled.Search }),
    Library(R.string.tab_library, { Icons.Filled.Favorite }),
}

/**
 * A screen over the tabs: the opened album's tracks, the full player, an artist's page, the settings (from the
 * library's corner), the debug and taste poll.
 */
private enum class Screen { Album, Player, ArtistPage, Settings, Debug, Artists }

/**
 * The tabs and the screens over them; each new count of [links] (shared links opened) shows the opened album, and of
 * [players] (taps on the system's media card or notification) the full player.
 */
@Composable
fun MainScreen(
    graph: AppGraph,
    links: Int,
    players: Int,
    modifier: Modifier = Modifier,
) {
    val recs by graph.recs.state.collectAsState()
    val catalogState by graph.catalog.state.collectAsState()
    // Liked artists first, by an album of theirs: the recommendations seed from the albums' artists.
    val liked = catalogState.likedArtists + catalogState.liked
    // On launch and on each like: the recommendations follow the likes.
    LaunchedEffect(liked) { graph.recs.refresh(liked) }
    val screen = modifier.background(MaterialTheme.colorScheme.background).then(if (isTv()) TvMargins else Modifier)
    // Right after the taste poll, the first launch asks for a Soulseek login unless there is one.
    var askSoulseek by rememberSaveable { mutableStateOf(false) }
    // The first launch asks for the user's taste before anything else.
    if (recs.needsPoll) {
        ArtistPollScreen(
            graph.recs,
            onFinish = {
                askSoulseek =
                    graph.settings
                        .load()
                        .soulseekLogin
                        .isBlank()
                graph.recs.finishPoll(liked)
            },
            modifier = screen.safeDrawingPadding(),
        )
    } else if (askSoulseek) {
        SoulseekLoginScreen(
            graph.settings,
            graph.loginSoulseek,
            onFinish = { askSoulseek = false },
            modifier = screen.safeDrawingPadding(),
        )
    } else {
        Tabs(graph, links, players, screen)
    }
}

@Composable
private fun Tabs(
    graph: AppGraph,
    links: Int,
    players: Int,
    modifier: Modifier = Modifier,
) {
    var tab by rememberSaveable { mutableStateOf(Tab.Vibe) }
    // What was opened over the tab, the last on top; back closes it, a tab tap closes them all.
    var screens by rememberSaveable { mutableStateOf(listOf<Screen>()) }
    // The artist whose page is open.
    var artist by rememberSaveable { mutableStateOf("") }
    val top = screens.lastOrNull()
    // Opening a screen from the full player (the album, a shared link) closes the player too.
    val open = { screen: Screen -> screens = screens.filterNot { it == screen || it == Screen.Player } + screen }
    val select = { item: Tab ->
        tab = item
        screens = emptyList()
    }
    LaunchedEffect(links) { if (links > 0) open(Screen.Album) }
    LaunchedEffect(players) { if (players > 0) open(Screen.Player) }
    BackHandler(enabled = top != null) { screens = screens.dropLast(1) }
    // Landscape head units are short: tabs go to a side rail instead of eating the height.
    val isWide = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val showTabs = top != Screen.Player
    Scaffold(
        modifier = modifier.fillMaxSize(),
        bottomBar = {
            // Without the tab bar the mini-player is the lowest thing on screen and keeps off the system bar.
            Column(modifier = if (isWide) Modifier.navigationBarsPadding() else Modifier) {
                if (showTabs) MiniPlayer(graph.stream, graph.catalog, onOpen = { open(Screen.Player) })
                if (showTabs && !isWide) TabBar(tab, select)
            }
        },
    ) { padding ->
        var content = Modifier.padding(padding)
        if (isWide && showTabs) {
            NavigationRail(modifier = content) {
                Tab.entries.forEach { item ->
                    NavigationRailItem(
                        selected = item == tab,
                        onClick = { select(item) },
                        icon = { Icon(item.icon(), contentDescription = null) },
                        label = { Text(stringResource(item.title)) },
                    )
                }
            }
            content = content.padding(start = RAIL_WIDTH)
        }
        // Each screen keeps its state while away: back from an album, the search shows the same query and tab.
        val saved = rememberSaveableStateHolder()
        saved.SaveableStateProvider(top?.name ?: tab.name) {
            ScreenContent(
                top,
                tab,
                graph,
                onScreen = open,
                onBack = { screens = screens.dropLast(1) },
                artist = artist,
                onArtist = {
                    artist = it
                    open(Screen.ArtistPage)
                },
                modifier = content,
            )
        }
    }
}

@Composable
private fun TabBar(
    tab: Tab,
    onSelect: (Tab) -> Unit,
) {
    NavigationBar {
        Tab.entries.forEach { item ->
            NavigationBarItem(
                selected = item == tab,
                onClick = { onSelect(item) },
                icon = { Icon(item.icon(), contentDescription = null) },
                label = { Text(stringResource(item.title)) },
            )
        }
    }
}

/** The [top] screen over the tabs, or the [tab] itself when nothing is open over it. */
@Composable
private fun ScreenContent(
    top: Screen?,
    tab: Tab,
    graph: AppGraph,
    onScreen: (Screen) -> Unit,
    onBack: () -> Unit,
    artist: String,
    onArtist: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val toAlbum = { onScreen(Screen.Album) }
    val openAlbum = { album: Album ->
        graph.catalog.open(album)
        onScreen(Screen.Album)
    }
    val player = @Composable {
        PlayerScreen(
            graph.stream,
            graph.catalog,
            graph.cast,
            graph.lyrics,
            graph.karaoke,
            onBack,
            toAlbum,
            onArtist,
            graph.vibe::dislike,
            modifier,
        )
    }
    val settings = @Composable {
        SettingsScreen(
            store = graph.settings,
            catalog = graph.catalog,
            onSave = { graph.engine.setSeeding(it.seeding) },
            loginSoulseek = graph.loginSoulseek,
            cacheBytes = graph::cacheBytes,
            clearCache = graph::clearCache,
            onDebug = { onScreen(Screen.Debug) },
            onArtists = { onScreen(Screen.Artists) },
            modifier = modifier,
        )
    }
    when (top) {
        Screen.Album -> StreamScreen(graph.stream, graph.catalog, onBack, onArtist, modifier)
        Screen.Player -> player()
        Screen.ArtistPage -> ArtistScreen(graph.catalog, artist, openAlbum, onBack, modifier)
        Screen.Settings -> settings()
        Screen.Debug -> DebugScreen(graph.stream, graph.search, graph.vibe.stats, toAlbum, modifier = modifier)
        Screen.Artists -> ArtistPollScreen(graph.recs, onFinish = onBack, modifier = modifier)
        null -> TabContent(tab, graph, openAlbum, onScreen, onArtist, modifier)
    }
}

@Composable
private fun TabContent(
    tab: Tab,
    graph: AppGraph,
    openAlbum: (Album) -> Unit,
    onScreen: (Screen) -> Unit,
    onArtist: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    when (tab) {
        Tab.Library -> {
            LibraryScreen(
                graph.catalog,
                graph.stream,
                graph.settings,
                openAlbum,
                onTrack = { track ->
                    graph.catalog.open(track.album, track.title)
                    onScreen(Screen.Album)
                },
                onArtist = onArtist,
                onSettings = { onScreen(Screen.Settings) },
                modifier = modifier,
            )
        }

        Tab.Search -> {
            SearchScreen(
                catalog = graph.catalog,
                recs = graph.recs,
                onAlbum = openAlbum,
                onArtist = onArtist,
                onLink = { link ->
                    graph.stream.open(link)
                    onScreen(Screen.Album)
                },
                onWarm = graph::warmCatalogs,
                onTrack = { track ->
                    graph.catalog.open(track.album, track.title)
                    onScreen(Screen.Album)
                },
                modifier = modifier,
            )
        }

        Tab.Vibe -> {
            VibeScreen(graph.vibe, graph.stream, modifier = modifier)
        }
    }
}
