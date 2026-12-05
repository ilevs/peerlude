package io.github.ilevs.peerlude.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.ilevs.peerlude.R
import io.github.ilevs.peerlude.cast.CastController
import io.github.ilevs.peerlude.cast.PeerludeTv
import io.github.ilevs.peerlude.cast.PhoneMic
import io.github.ilevs.peerlude.cast.TvReceiver
import io.github.ilevs.peerlude.cast.TvSender
import io.github.ilevs.peerlude.catalog.Lyrics
import kotlinx.coroutines.delay

private const val TICK_MS = 100L

/** While a TV running Peerlude plays: the phone's mic to the TV on or off, with the voice's delay to its speaker. */
@Composable
internal fun SingButton(
    cast: CastController,
    mic: PhoneMic,
    sender: TvSender,
    modifier: Modifier = Modifier,
) {
    val active by cast.active.collectAsState()
    val isOn by mic.isOn.collectAsState()
    val delay by sender.delay.collectAsState()
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission(), mic::setOn)
    val context = LocalContext.current
    if (active !is PeerludeTv) return
    Row(verticalAlignment = Alignment.CenterVertically, modifier = modifier) {
        val shown = delay
        if (isOn && shown != null) {
            Text(stringResource(R.string.tv_voice_delay, shown.total), style = MaterialTheme.typography.labelSmall)
        }
        IconButton(
            onClick = {
                val granted =
                    context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                when {
                    isOn -> mic.setOn(false)
                    granted -> mic.setOn(true)
                    else -> ask.launch(Manifest.permission.RECORD_AUDIO)
                }
            },
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_voice_search),
                contentDescription = stringResource(if (isOn) R.string.tv_mic_off else R.string.tv_mic_on),
                tint = if (isOn) MaterialTheme.colorScheme.primary else LocalContentColor.current,
            )
        }
    }
}

/** The TV while a phone sings through it: the track and its lyrics, big, on a screen that stays on. */
@Composable
internal fun TvSingScreen(
    receiver: TvReceiver,
    modifier: Modifier = Modifier,
) {
    val show by receiver.show.collectAsState()
    val position by produceState(receiver.positionMs, receiver) {
        while (true) {
            value = receiver.positionMs
            delay(TICK_MS)
        }
    }
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    val current = show ?: return
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier.fillMaxSize(),
    ) {
        Text(current.title, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
        Text(current.artist, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        val lines = current.lines
        if (lines == null) {
            Text(
                stringResource(R.string.tv_singing),
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
            )
        } else {
            // The phone holds the player: a line tapped on the TV does nothing.
            LyricLines(
                Lyrics(lines, synced = true),
                position,
                MaterialTheme.typography.displaySmall,
                onLine = {},
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
        }
    }
}
