package io.github.aedev.flow.ui.components.videoplayer.controls

import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Forward10
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.aedev.flow.R
import io.github.aedev.flow.player.dlna.DlnaCastManager
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Floating cast remote: a small draggable bubble over the player while casting. Tapping it opens a
 * panel with play/pause, ±10s seek, a progress slider, the TV volume (when the TV exposes volume
 * control) and the TV-only switch that keeps the phone silent and paused.
 */
@Composable
internal fun CastRemoteBubble() {
    val device by DlnaCastManager.currentDevice.collectAsStateWithLifecycle()
    val currentDevice = device ?: return
    val position by DlnaCastManager.castPosition.collectAsStateWithLifecycle()
    val duration by DlnaCastManager.castDuration.collectAsStateWithLifecycle()
    val playing by DlnaCastManager.castPlaying.collectAsStateWithLifecycle()
    val volume by DlnaCastManager.castVolume.collectAsStateWithLifecycle()
    val bubbleVisible by DlnaCastManager.bubbleVisible.collectAsStateWithLifecycle()
    val overlayBubble by DlnaCastManager.overlayBubble.collectAsStateWithLifecycle()
    val phoneMuted by DlnaCastManager.phoneMuted.collectAsStateWithLifecycle()
    val phonePictureOff by DlnaCastManager.phonePictureOff.collectAsStateWithLifecycle()
    // The system overlay bubble covers every screen including this one; don't draw a second bubble.
    if (overlayBubble) return

    // gx6: the remote was hidden (from its own close button, the shade card or settings) -
    // leave a small chip in the player corner so it can always be brought back without hunting.
    if (!bubbleVisible) {
        Box(modifier = Modifier.fillMaxSize()) {
            Surface(
                modifier =
                    Modifier
                        .align(Alignment.TopStart)
                        .padding(start = 16.dp, top = 72.dp)
                        .size(40.dp),
                shape = CircleShape,
                color = Color.Black.copy(alpha = 0.6f),
                onClick = { DlnaCastManager.setBubbleVisible(true) },
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Rounded.Cast,
                        contentDescription = stringResource(R.string.dlna_cast_show_bubble),
                        tint = Color.White,
                    )
                }
            }
        }
        return
    }

    // Phone-audio mute is applied by DlnaCastManager (works with the overlay bubble too).

    var expanded by remember { mutableStateOf(false) }
    var scrubPosition by remember { mutableFloatStateOf(0f) }
    var scrubbing by remember { mutableStateOf(false) }
    var volumeDrag by remember { mutableFloatStateOf(-1f) }
    var bubbleX by remember { mutableFloatStateOf(0f) }
    var bubbleY by remember { mutableFloatStateOf(0f) }

    Box(modifier = Modifier.fillMaxSize()) {
        if (expanded) {
            Surface(
                modifier =
                    Modifier
                        .align(Alignment.Center)
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp),
                shape = RoundedCornerShape(16.dp),
                color = Color.Black.copy(alpha = 0.85f),
            ) {
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.dlna_cast_remote_title, currentDevice.friendlyName),
                            style = MaterialTheme.typography.labelMedium,
                            color = Color.White.copy(alpha = 0.8f),
                        )
                        Row {
                            IconButton(onClick = {
                                expanded = false
                                DlnaCastManager.setBubbleVisible(false)
                            }) {
                                Icon(
                                    Icons.Rounded.VisibilityOff,
                                    contentDescription = stringResource(R.string.dlna_cast_hide_bubble),
                                    tint = Color.White.copy(alpha = 0.8f),
                                )
                            }
                            IconButton(onClick = { expanded = false }) {
                                Icon(
                                    Icons.Rounded.Close,
                                    contentDescription = stringResource(R.string.dlna_cast_remote_close),
                                    tint = Color.White.copy(alpha = 0.8f),
                                )
                            }
                        }
                    }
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
                            IconButton(onClick = { DlnaCastManager.toggleCastMute() }) {
                                Icon(
                                    if (volume > 0) Icons.AutoMirrored.Rounded.VolumeUp else Icons.AutoMirrored.Rounded.VolumeOff,
                                    contentDescription = stringResource(if (volume > 0) R.string.dlna_cast_mute else R.string.dlna_cast_unmute),
                                    tint = Color.White.copy(alpha = 0.8f),
                                )
                            }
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
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.dlna_cast_phone_silent),
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = 0.9f),
                        )
                        Switch(
                            checked = phoneMuted,
                            onCheckedChange = { DlnaCastManager.setPhoneMuted(it) },
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.dlna_cast_phone_picture_off),
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = 0.9f),
                        )
                        Switch(
                            checked = phonePictureOff,
                            onCheckedChange = { DlnaCastManager.setPhonePictureOff(it) },
                        )
                    }
                    androidx.compose.material3.TextButton(
                        onClick = { DlnaCastManager.disconnect() },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.dlna_cast_stop),
                            color = Color(0xFFFF5252),
                        )
                    }
                }
            }
        } else {
            Surface(
                modifier =
                    Modifier
                        .align(Alignment.BottomEnd)
                        .offset { IntOffset(bubbleX.roundToInt(), bubbleY.roundToInt()) }
                        .padding(end = 16.dp, bottom = 170.dp)
                        .pointerInput(Unit) {
                            detectDragGestures(
                                onDrag = { change, dragAmount ->
                                    change.consume()
                                    bubbleX += dragAmount.x
                                    bubbleY += dragAmount.y
                                },
                            )
                        },
                shape = CircleShape,
                color = Color.Black.copy(alpha = 0.72f),
                onClick = { expanded = true },
            ) {
                Icon(
                    Icons.Rounded.Cast,
                    contentDescription = stringResource(R.string.dlna_cast_remote_open),
                    tint = Color.White,
                    modifier = Modifier.padding(12.dp).size(24.dp),
                )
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


/**
 * The picture-off cover: blacks out Flow's own player area while the TV keeps playing. Independent
 * of the bubble so it also works when the floating remote lives in the system overlay.
 */
@Composable
internal fun CastPictureOffCover() {
    val device by DlnaCastManager.currentDevice.collectAsStateWithLifecycle()
    val phonePictureOff by DlnaCastManager.phonePictureOff.collectAsStateWithLifecycle()
    val currentDevice = device ?: return
    if (!phonePictureOff) return
    Surface(modifier = Modifier.fillMaxSize(), color = Color.Black) {
        Box(modifier = Modifier.fillMaxSize()) {
            Text(
                text = stringResource(R.string.dlna_cast_remote_title, currentDevice.friendlyName),
                style = MaterialTheme.typography.bodySmall,
                color = Color.White.copy(alpha = 0.5f),
                modifier = Modifier.align(Alignment.Center),
            )
        }
    }
}
