package io.github.aedev.flow.ui.components.videoplayer.controls

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Forward10
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.aedev.flow.R
import io.github.aedev.flow.player.dlna.DlnaCastManager
import java.util.Locale

/**
 * Small remote for the TV while casting: play/pause, ±10s seek, a progress slider and, on
 * renderers that expose volume control, a volume slider. Rendered over the player; hidden when
 * nothing is being cast.
 */
@Composable
internal fun CastRemoteBar() {
    val device by DlnaCastManager.currentDevice.collectAsStateWithLifecycle()
    val currentDevice = device ?: return
    val position by DlnaCastManager.castPosition.collectAsStateWithLifecycle()
    val duration by DlnaCastManager.castDuration.collectAsStateWithLifecycle()
    val playing by DlnaCastManager.castPlaying.collectAsStateWithLifecycle()
    val volume by DlnaCastManager.castVolume.collectAsStateWithLifecycle()

    var scrubPosition by remember { mutableFloatStateOf(0f) }
    var scrubbing by remember { mutableStateOf(false) }
    var volumeDrag by remember { mutableFloatStateOf(-1f) }

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .padding(start = 16.dp, end = 16.dp, bottom = 110.dp),
    ) {
        Surface(
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = Color.Black.copy(alpha = 0.72f),
        ) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text(
                    text = stringResource(R.string.dlna_cast_remote_title, currentDevice.friendlyName),
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White.copy(alpha = 0.8f),
                )
                val durationSeconds = (duration / 1000).coerceAtLeast(0)
                val shownSeconds =
                    if (scrubbing) {
                        scrubPosition.toLong()
                    } else {
                        (position / 1000).coerceIn(0, durationSeconds.coerceAtLeast(0))
                    }
                if (durationSeconds > 0) {
                    Slider(
                        value = shownSeconds.toFloat().coerceIn(0f, durationSeconds.toFloat()),
                        onValueChange = {
                            scrubbing = true
                            scrubPosition = it
                        },
                        onValueChangeFinished = {
                            DlnaCastManager.castSeekTo(scrubPosition.toLong() * 1000)
                            scrubbing = false
                        },
                        valueRange = 0f..durationSeconds.toFloat(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(formatCastTime(shownSeconds), style = MaterialTheme.typography.labelSmall, color = Color.White.copy(alpha = 0.8f))
                        Text(formatCastTime(durationSeconds), style = MaterialTheme.typography.labelSmall, color = Color.White.copy(alpha = 0.8f))
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { DlnaCastManager.seekRelative(-10) }) {
                        Icon(Icons.Rounded.Replay10, contentDescription = stringResource(R.string.dlna_cast_seek_back), tint = Color.White)
                    }
                    IconButton(onClick = { DlnaCastManager.toggleCastPlayback() }, modifier = Modifier.size(56.dp)) {
                        Icon(
                            if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = stringResource(if (playing) R.string.dlna_cast_pause else R.string.dlna_cast_play),
                            tint = Color.White,
                            modifier = Modifier.size(36.dp),
                        )
                    }
                    IconButton(onClick = { DlnaCastManager.seekRelative(10) }) {
                        Icon(Icons.Rounded.Forward10, contentDescription = stringResource(R.string.dlna_cast_seek_forward), tint = Color.White)
                    }
                }
                if (volume >= 0) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.AutoMirrored.Rounded.VolumeUp,
                            contentDescription = stringResource(R.string.dlna_cast_volume),
                            tint = Color.White.copy(alpha = 0.8f),
                        )
                        Slider(
                            value = if (volumeDrag >= 0f) volumeDrag else volume.toFloat(),
                            onValueChange = { volumeDrag = it },
                            onValueChangeFinished = {
                                DlnaCastManager.setCastVolume(volumeDrag.toInt())
                                volumeDrag = -1f
                            },
                            valueRange = 0f..100f,
                            modifier = Modifier.fillMaxWidth().padding(start = 8.dp),
                        )
                    }
                }
            }
        }
    }
}

private fun formatCastTime(totalSeconds: Long): String {
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}
