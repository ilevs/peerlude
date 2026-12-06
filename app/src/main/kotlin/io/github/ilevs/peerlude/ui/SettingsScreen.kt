package io.github.ilevs.peerlude.ui

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import io.github.ilevs.peerlude.R
import io.github.ilevs.peerlude.SettingsStore
import io.github.ilevs.peerlude.UserSettings
import io.github.ilevs.peerlude.catalog.CatalogController
import io.github.ilevs.peerlude.search.ProxyType
import io.github.ilevs.peerlude.search.parseProxyLink
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

// As in Spotify.
private const val MAX_CROSSFADE_S = 12

// Four phone screens of found tracks: past that a search costs more traffic than it saves taps.
private const val MAX_TRACKS_AHEAD = 32

@Composable
fun SettingsScreen(
    store: SettingsStore,
    catalog: CatalogController,
    onSave: (UserSettings) -> Unit,
    loginSoulseek: suspend (UserSettings) -> String?,
    cacheBytes: suspend () -> Long,
    clearCache: suspend () -> Unit,
    onDebug: () -> Unit,
    onArtists: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var settings by remember { mutableStateOf(store.load()) }
    // The answer of the Soulseek login that the save starts, shown over the save button.
    var soulseek by remember { mutableStateOf<String?>(null) }
    val connected = stringResource(R.string.soulseek_connected)
    val loggingIn = stringResource(R.string.soulseek_logging_in)
    val scope = rememberCoroutineScope()
    val save: () -> Unit = {
        store.save(settings)
        onSave(settings)
        val saved = settings
        scope.launch {
            soulseek = loggingIn.takeIf { saved.soulseekLogin.isNotBlank() }
            soulseek = loginSoulseek(saved) ?: connected.takeIf { saved.soulseekLogin.isNotBlank() }
        }
    }
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(stringResource(R.string.favorite_artists), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.favorite_artists_hint), style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = onArtists) { Text(stringResource(R.string.favorite_artists_change)) }
        Text(stringResource(R.string.soulseek_section), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.soulseek_hint), style = MaterialTheme.typography.bodySmall)
        Credentials(settings.soulseekLogin, settings.soulseekPassword, onChange = { login, password ->
            settings = settings.copy(soulseekLogin = login, soulseekPassword = password)
        })
        ProxySection(settings, onChange = { settings = it })
        Toggle(R.string.seeding, R.string.seeding_hint, settings.seeding, onChange = {
            settings = settings.copy(seeding = it)
        })
        Toggle(R.string.cache_downloaded, R.string.cache_downloaded_hint, settings.cacheDownloaded, onChange = {
            settings = settings.copy(cacheDownloaded = it)
        })
        Toggle(R.string.cache_played, R.string.cache_played_hint, settings.cachePlayed, onChange = {
            settings = settings.copy(cachePlayed = it)
        })
        Sliders(settings, store, onChange = { settings = it })
        CacheSize(cacheBytes, clearCache)
        Field(R.string.cache_limit, settings.cacheLimitGb, keyboardType = KeyboardType.Decimal, onValueChange = {
            settings = settings.copy(cacheLimitGb = it)
        })
        Text(stringResource(R.string.cache_limit_hint), style = MaterialTheme.typography.bodySmall)
        // Above the button: under it the answer could be below the screen's edge.
        soulseek?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        Button(onClick = save) { Text(stringResource(R.string.save)) }
        LibrarySync(catalog)
        // Opening a magnet by hand and the torrent's peers and trackers: for checking, not for listening.
        OutlinedButton(onClick = onDebug) { Text(stringResource(R.string.tab_debug)) }
    }
}

/**
 * The first launch's Soulseek login, after the taste poll: the one source with an account, which the app creates at
 * the first login. Skipped or not, the settings keep the login for later.
 */
@Composable
fun SoulseekLoginScreen(
    store: SettingsStore,
    loginSoulseek: suspend (UserSettings) -> String?,
    onFinish: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var settings by remember { mutableStateOf(store.load()) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val buttons = remember { FocusRequester() }
    BackHandler(onBack = onFinish)
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(stringResource(R.string.soulseek_ask_title), style = MaterialTheme.typography.headlineSmall)
        Text(stringResource(R.string.soulseek_hint), style = MaterialTheme.typography.bodyMedium)
        Text(stringResource(R.string.soulseek_ask_hint), style = MaterialTheme.typography.bodyMedium)
        Field(R.string.login, settings.soulseekLogin, onValueChange = {
            settings = settings.copy(soulseekLogin = it)
            error = null
        })
        // Down from the password goes to the buttons by name: a TV remote found nothing below it at times (CI).
        Field(
            R.string.password,
            settings.soulseekPassword,
            isSecret = true,
            modifier = Modifier.focusProperties { down = buttons },
            onValueChange = {
                settings = settings.copy(soulseekPassword = it)
                error = null
            },
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            TextButton(onClick = onFinish, modifier = Modifier.focusRequester(buttons)) {
                Text(stringResource(R.string.poll_skip))
            }
            Button(
                onClick = {
                    store.save(settings)
                    busy = true
                    scope.launch {
                        error = loginSoulseek(settings)
                        busy = false
                        if (error == null) onFinish()
                    }
                },
                enabled = !busy && settings.soulseekLogin.isNotBlank(),
            ) { Text(stringResource(if (busy) R.string.soulseek_logging_in else R.string.soulseek_log_in)) }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

/** Proxy type, address or a pasted link, port and login. */
@Composable
private fun ProxySection(
    settings: UserSettings,
    onChange: (UserSettings) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.proxy_section), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.proxy_hint), style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ProxyType.entries.forEach { type ->
                FilterChip(
                    selected = settings.proxyType == type,
                    onClick = { onChange(settings.copy(proxyType = type)) },
                    label = { Text(type.name) },
                )
            }
        }
        // A pasted link fills every proxy field at once.
        Field(R.string.proxy_host, settings.proxyHost, onValueChange = { text ->
            val link = parseProxyLink(text)
            onChange(
                if (link == null) {
                    settings.copy(proxyHost = text)
                } else {
                    settings.copy(
                        proxyHost = link.host,
                        proxyPort = link.port.toString(),
                        proxyUser = link.username,
                        proxyPassword = link.password,
                        proxyType = link.type,
                    )
                },
            )
        })
        if ("://" in settings.proxyHost) {
            Text(
                stringResource(R.string.proxy_link_unknown),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Field(R.string.proxy_port, settings.proxyPort, keyboardType = KeyboardType.Number, onValueChange = {
            onChange(settings.copy(proxyPort = it))
        })
        Credentials(settings.proxyUser, settings.proxyPassword, onChange = { login, password ->
            onChange(settings.copy(proxyUser = login, proxyPassword = password))
        })
    }
}

/** Crossfade and how many found tracks get their opening ahead; each applies when its slider is let go. */
@Composable
private fun Sliders(
    settings: UserSettings,
    store: SettingsStore,
    onChange: (UserSettings) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val seconds = settings.crossfadeSeconds
        CountSlider(
            title = R.string.crossfade,
            text =
                if (seconds == 0) {
                    stringResource(R.string.crossfade_off)
                } else {
                    stringResource(R.string.crossfade_seconds, seconds)
                },
            value = seconds,
            max = MAX_CROSSFADE_S,
            onChange = { onChange(settings.copy(crossfadeSeconds = it)) },
            // Applies at once, without the other fields' unsaved edits.
            onFinish = { store.save(store.load().copy(crossfadeSeconds = settings.crossfadeSeconds)) },
        )
        val ahead = settings.tracksAhead
        CountSlider(
            title = R.string.tracks_ahead,
            text =
                if (ahead == 0) {
                    stringResource(R.string.tracks_ahead_off)
                } else {
                    stringResource(R.string.tracks_ahead_count, ahead)
                },
            value = ahead,
            max = MAX_TRACKS_AHEAD,
            onChange = { onChange(settings.copy(tracksAhead = it)) },
            onFinish = { store.save(store.load().copy(tracksAhead = settings.tracksAhead)) },
        )
    }
}

/** A whole number from 0 to [max], [text] saying what it means. */
@Composable
private fun CountSlider(
    @StringRes title: Int,
    text: String,
    value: Int,
    max: Int,
    onChange: (Int) -> Unit,
    onFinish: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = stringResource(title)
    Column(modifier = modifier) {
        Text(label, style = MaterialTheme.typography.titleMedium)
        Text(text, style = MaterialTheme.typography.bodySmall)
        Slider(
            value = value.toFloat(),
            onValueChange = { onChange(it.roundToInt()) },
            onValueChangeFinished = onFinish,
            valueRange = 0f..max.toFloat(),
            steps = max - 1,
            modifier = Modifier.semantics { contentDescription = label },
        )
    }
}

@Composable
private fun Toggle(
    @StringRes title: Int,
    @StringRes hint: Int,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(hint), style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

/** The space the downloaded audio takes, and a button that frees it. */
@Composable
private fun CacheSize(
    cacheBytes: suspend () -> Long,
    clearCache: suspend () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var bytes by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(cacheBytes) { bytes = cacheBytes() }
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        val size = bytes?.let { Formatter.formatShortFileSize(context, it) } ?: "…"
        Text(stringResource(R.string.cache_size, size), modifier = Modifier.weight(1f))
        OutlinedButton(onClick = {
            scope.launch {
                bytes = null
                clearCache()
                bytes = cacheBytes()
            }
        }, enabled = bytes != null) { Text(stringResource(R.string.cache_clear)) }
    }
}

@Composable
private fun Credentials(
    login: String,
    password: String,
    onChange: (login: String, password: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Field(R.string.login, login, onValueChange = { onChange(it, password) })
        Field(R.string.password, password, isSecret = true, onValueChange = { onChange(login, it) })
    }
}

@Composable
private fun Field(
    @StringRes label: Int,
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    isSecret: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(stringResource(label)) },
        singleLine = true,
        visualTransformation = if (isSecret) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions =
            KeyboardOptions(keyboardType = if (isSecret) KeyboardType.Password else keyboardType),
        modifier =
            modifier.fillMaxWidth().remoteKeys(
                LocalFocusManager.current,
                LocalSoftwareKeyboardController.current,
                LocalInputModeManager.current,
            ),
    )
}
