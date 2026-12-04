package io.github.aedev.flow.player.dlna

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import io.github.aedev.flow.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * The cast controls in the notification shade: a media card backed by [CastMediaSession], so it
 * carries a draggable seek bar plus play/pause. A second card ([postControls]) is a custom
 * RemoteViews glass card with sections for ±10s and the position, TV volume (minus, level /
 * mute, plus), play/pause, Stop video and Disconnect; it does not depend on the OEM media
 * template, which drops notification actions on some devices (HONOR/MagicOS). The phone's own
 * volume keys are never touched. Lives only while a video cast is active. Actions arrive as
 * broadcasts to [receiver].
 */
internal object CastNotification {
    private const val TAG = "CastNotification"
    private const val CHANNEL_ID = "cast_remote"
    private const val NOTIFICATION_ID = 4210
    private const val CONTROLS_NOTIFICATION_ID = 4212
    private const val VOLUME_NOTIFICATION_ID = 4213
    private const val ACTION_PREFIX = "io.github.aedev.flow.cast."
    const val ACTION_PLAY_PAUSE = ACTION_PREFIX + "PLAY_PAUSE"
    const val ACTION_SEEK_BACK = ACTION_PREFIX + "SEEK_BACK"
    const val ACTION_SEEK_FORWARD = ACTION_PREFIX + "SEEK_FORWARD"
    const val ACTION_STOP = ACTION_PREFIX + "STOP"
    const val ACTION_TOGGLE_BUBBLE = ACTION_PREFIX + "TOGGLE_BUBBLE"
    const val ACTION_VOL_DOWN = ACTION_PREFIX + "VOL_DOWN"
    const val ACTION_VOL_UP = ACTION_PREFIX + "VOL_UP"
    const val ACTION_VOL_MUTE = ACTION_PREFIX + "VOL_MUTE"
    const val ACTION_DISCONNECT = ACTION_PREFIX + "DISCONNECT"

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var updateJob: Job? = null
    private var volumeJob: Job? = null
    private var appContext: Context? = null
    private var title: String = ""
    private var receiverRegistered = false

    fun show(
        context: Context,
        videoTitle: String,
    ) {
        appContext = context.applicationContext
        title = videoTitle
        ensureChannel()
        ensureReceiver()
        updateJob?.cancel()
        updateJob =
            scope.launch {
                // MediaSessionCompat needs a thread with a Looper; show() is called from the cast
                // coroutine on an IO thread, so the session is created here on Main. Any failure
                // here must never fail the cast itself.
                runCatching { CastMediaSession.start(context.applicationContext, videoTitle) }
                    .onFailure { Log.w(TAG, "media session failed: ${it.message}") }
                while (true) {
                    runCatching { post() }.onFailure { Log.w(TAG, "post failed: ${it.message}") }
                    // gx7: the controls card carries the position line, so it is reposted with
                    // the same 2 s tick as the media card.
                    runCatching { postControls() }.onFailure { Log.w(TAG, "controls post failed: ${it.message}") }
                    delay(2_000)
                }
            }
        volumeJob?.cancel()
        volumeJob =
            scope.launch {
                // Repost the controls card as soon as the TV's volume or the circle toggle
                // changes so its labels never lag the real state.
                launch { DlnaCastManager.castVolume.collect { runCatching { postControls() } } }
                launch { DlnaCastManager.castPlaying.collect { runCatching { postControls() } } }
                launch { DlnaCastManager.bubbleVisible.collect { runCatching { postControls() } } }
            }
        runCatching { postControls() }
    }

    fun hide() {
        updateJob?.cancel()
        updateJob = null
        volumeJob?.cancel()
        volumeJob = null
        CastMediaSession.stop()
        appContext?.let { context ->
            runCatching { NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID) }
            runCatching { NotificationManagerCompat.from(context).cancel(CONTROLS_NOTIFICATION_ID) }
            runCatching { NotificationManagerCompat.from(context).cancel(VOLUME_NOTIFICATION_ID) }
            if (receiverRegistered) {
                runCatching { context.unregisterReceiver(receiver) }
                receiverRegistered = false
            }
        }
        appContext = null
    }

    private fun post() {
        val context = appContext ?: return
        CastMediaSession.update()
        val playing = DlnaCastManager.castPlaying.value
        val positionSeconds = DlnaCastManager.castPosition.value / 1000
        val durationSeconds = DlnaCastManager.castDuration.value / 1000
        val stateText = if (playing) R.string.dlna_cast_playing else R.string.dlna_cast_paused
        val text =
            if (durationSeconds > 0) {
                "${context.getString(stateText)} · ${formatTime(positionSeconds)} / ${formatTime(durationSeconds)}"
            } else {
                context.getString(stateText)
            }
        val launchIntent =
            context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
                PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            }
        val mediaStyle =
            androidx.media.app.NotificationCompat
                .MediaStyle()
                .also { style -> CastMediaSession.token?.let { style.setMediaSession(it) } }
                // Back 10s, play/pause and forward 10s are visible when collapsed; the circle
                // toggle and stop show once the card is expanded.
                .setShowActionsInCompactView(0, 1, 2)
        val builder =
            NotificationCompat
                .Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification_logo)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setStyle(mediaStyle)
                .apply { launchIntent?.let { setContentIntent(it) } }
                .addAction(android.R.drawable.ic_media_rew, context.getString(R.string.dlna_cast_seek_back), action(ACTION_SEEK_BACK))
                .addAction(
                    if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                    context.getString(if (playing) R.string.dlna_cast_pause else R.string.dlna_cast_play),
                    action(ACTION_PLAY_PAUSE),
                ).addAction(android.R.drawable.ic_media_ff, context.getString(R.string.dlna_cast_seek_forward), action(ACTION_SEEK_FORWARD))
                .addAction(
                    0,
                    context.getString(
                        if (DlnaCastManager.bubbleVisible.value) R.string.dlna_cast_hide_bubble else R.string.dlna_cast_show_bubble,
                    ),
                    CastBubbleService.togglePendingIntent(context),
                ).addAction(0, context.getString(R.string.dlna_cast_stop_video), action(ACTION_STOP))
                .addAction(0, context.getString(R.string.dlna_cast_disconnect), action(ACTION_DISCONNECT))
        // Without the draw-over-apps grant the floating remote can only live inside the player.
        if (!CastBubbleService.isAvailable(context)) {
            val overlaySettings =
                PendingIntent.getActivity(
                    context,
                    7,
                    Intent(
                        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:${context.packageName}"),
                    ),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            builder.addAction(0, context.getString(R.string.dlna_cast_enable_overlay), overlaySettings)
        }
        runCatching { NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, builder.build()) }
            .onFailure { Log.w(TAG, "notify failed: ${it.message}") }
    }

    /**
     * gx8: the glass controls card. The HONOR (MagicOS) media template drops notification actions
     * and the session's rewind/ff/stop, so every control lives in this custom RemoteViews card:
     * collapsed it is one row of pills under the height cap; expanded it is one card divided into
     * sections (seek with the position, volume, and a session row where Stop video and Disconnect
     * are separate). The media card above stays for its draggable seek bar and play/pause.
     */
    private fun postControls() {
        val context = appContext ?: return
        val playing = DlnaCastManager.castPlaying.value
        val positionSeconds = DlnaCastManager.castPosition.value / 1000
        val durationSeconds = DlnaCastManager.castDuration.value / 1000
        val volume = DlnaCastManager.castVolume.value
        val levelText =
            when {
                volume < 0 -> context.getString(R.string.dlna_cast_volume_unknown)
                volume == 0 -> context.getString(R.string.dlna_cast_muted)
                else -> context.getString(R.string.dlna_cast_volume_level, volume)
            }
        val playGlyph = if (playing) "\u23F8" else "\u25B6"
        val positionText =
            if (durationSeconds > 0) {
                "${formatTime(positionSeconds)} / ${formatTime(durationSeconds)}"
            } else {
                formatTime(positionSeconds)
            }
        val collapsed =
            android.widget.RemoteViews(context.packageName, R.layout.cast_controls_notification).apply {
                setTextViewText(R.id.cast_btn_play, playGlyph)
                setTextViewText(R.id.cast_btn_stop, context.getString(R.string.dlna_cast_stop_video_short))
                setTextViewText(R.id.cast_btn_disconnect, context.getString(R.string.dlna_cast_disconnect_short))
                action(ACTION_SEEK_BACK)?.let { setOnClickPendingIntent(R.id.cast_btn_seek_back, it) }
                action(ACTION_PLAY_PAUSE)?.let { setOnClickPendingIntent(R.id.cast_btn_play, it) }
                action(ACTION_SEEK_FORWARD)?.let { setOnClickPendingIntent(R.id.cast_btn_seek_forward, it) }
                action(ACTION_STOP)?.let { setOnClickPendingIntent(R.id.cast_btn_stop, it) }
                action(ACTION_DISCONNECT)?.let { setOnClickPendingIntent(R.id.cast_btn_disconnect, it) }
            }
        val expanded =
            android.widget.RemoteViews(context.packageName, R.layout.cast_controls_notification_big).apply {
                setTextViewText(R.id.cast_controls_position, positionText)
                setTextViewText(R.id.cast_btn_play, playGlyph)
                setTextViewText(R.id.cast_btn_stop, context.getString(R.string.dlna_cast_stop_video))
                setTextViewText(R.id.cast_btn_disconnect, context.getString(R.string.dlna_cast_disconnect))
                setTextViewText(R.id.cast_btn_vol_level, levelText)
                setTextViewText(
                    R.id.cast_btn_circle,
                    context.getString(
                        if (DlnaCastManager.bubbleVisible.value) {
                            R.string.dlna_cast_hide_remote_short
                        } else {
                            R.string.dlna_cast_show_remote_short
                        },
                    ),
                )
                action(ACTION_SEEK_BACK)?.let { setOnClickPendingIntent(R.id.cast_btn_seek_back, it) }
                action(ACTION_PLAY_PAUSE)?.let { setOnClickPendingIntent(R.id.cast_btn_play, it) }
                action(ACTION_SEEK_FORWARD)?.let { setOnClickPendingIntent(R.id.cast_btn_seek_forward, it) }
                action(ACTION_VOL_DOWN)?.let { setOnClickPendingIntent(R.id.cast_btn_vol_down, it) }
                action(ACTION_VOL_MUTE)?.let { setOnClickPendingIntent(R.id.cast_btn_vol_level, it) }
                action(ACTION_VOL_UP)?.let { setOnClickPendingIntent(R.id.cast_btn_vol_up, it) }
                action(ACTION_STOP)?.let { setOnClickPendingIntent(R.id.cast_btn_stop, it) }
                CastBubbleService.togglePendingIntent(context).let { setOnClickPendingIntent(R.id.cast_btn_circle, it) }
                action(ACTION_DISCONNECT)?.let { setOnClickPendingIntent(R.id.cast_btn_disconnect, it) }
            }
        customCard(context, collapsed, expanded, CONTROLS_NOTIFICATION_ID, "controls")
    }

    private fun customCard(
        context: Context,
        views: android.widget.RemoteViews,
        bigViews: android.widget.RemoteViews?,
        notificationId: Int,
        tag: String,
    ) {
        val launchIntent =
            context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
                PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            }
        val builder =
            NotificationCompat
                .Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification_logo)
                .setCustomContentView(views)
                .setCustomBigContentView(bigViews ?: views)
                .setStyle(NotificationCompat.DecoratedCustomViewStyle())
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .apply { launchIntent?.let { setContentIntent(it) } }
        runCatching { NotificationManagerCompat.from(context).notify(notificationId, builder.build()) }
            .onFailure { Log.w(TAG, "$tag notify failed: ${it.message}") }
    }

    private fun stepVolume(delta: Int) {
        val current = DlnaCastManager.castVolume.value
        if (current < 0) return
        DlnaCastManager.setCastVolume(current + delta)
    }

    private fun action(name: String): PendingIntent? {
        val context = appContext ?: return null
        val intent = Intent(name).setPackage(context.packageName)
        return PendingIntent.getBroadcast(
            context,
            name.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun ensureChannel() {
        val context = appContext ?: return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, context.getString(R.string.dlna_cast_channel_name), NotificationManager.IMPORTANCE_LOW),
            )
        }
    }

    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context,
                intent: Intent,
            ) {
                when (intent.action) {
                    ACTION_PLAY_PAUSE -> DlnaCastManager.toggleCastPlayback()
                    ACTION_SEEK_BACK -> DlnaCastManager.seekRelative(-10)
                    ACTION_SEEK_FORWARD -> DlnaCastManager.seekRelative(10)
                    ACTION_STOP -> DlnaCastManager.stopPlayback()
                    ACTION_DISCONNECT -> {
                        // disconnect() hides the notification asynchronously; hide now so the
                        // refresh below cannot leave a ghost notification behind.
                        DlnaCastManager.disconnect()
                        hide()
                        return
                    }
                    ACTION_TOGGLE_BUBBLE -> DlnaCastManager.toggleBubble()
                    ACTION_VOL_DOWN -> stepVolume(-1)
                    ACTION_VOL_UP -> stepVolume(1)
                    ACTION_VOL_MUTE -> DlnaCastManager.toggleCastMute()
                    else -> return
                }
                post()
            }
        }

    private fun ensureReceiver() {
        val context = appContext ?: return
        if (receiverRegistered) return
        val filter =
            IntentFilter().apply {
                addAction(ACTION_PLAY_PAUSE)
                addAction(ACTION_SEEK_BACK)
                addAction(ACTION_SEEK_FORWARD)
                addAction(ACTION_STOP)
                addAction(ACTION_TOGGLE_BUBBLE)
                addAction(ACTION_VOL_DOWN)
                addAction(ACTION_VOL_UP)
                addAction(ACTION_VOL_MUTE)
                addAction(ACTION_DISCONNECT)
            }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
        receiverRegistered = true
    }

    private fun formatTime(totalSeconds: Long): String {
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }
}
