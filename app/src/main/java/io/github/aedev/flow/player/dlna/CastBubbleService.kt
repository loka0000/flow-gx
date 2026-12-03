package io.github.aedev.flow.player.dlna

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import io.github.aedev.flow.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * The cast session's foreground service: it keeps the process (the proxy server relaying the
 * stream to the TV, the media session and the notification) alive while the app is in the
 * background, and it hosts the floating remote as a system overlay when the user has granted
 * "draw over other apps". Without that permission the service still runs, just without the
 * overlay; the in-player bubble is the fallback there.
 */
internal class CastBubbleService : Service() {
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var windowManager: WindowManager? = null
    private var bubble: View? = null
    private var panel: View? = null
    private var tickJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        if (intent?.action == ACTION_TOGGLE) {
            // From the shade's show/hide button; syncBubbleService() restarts this service, and
            // the check below adds or drops the overlay views to match. The service itself keeps
            // running while casting: it is what keeps the cast alive in the background.
            DlnaCastManager.setBubbleVisible(!DlnaCastManager.bubbleVisible.value)
        }
        startForegroundWithNotice()
        if (Settings.canDrawOverlays(this) && DlnaCastManager.bubbleVisible.value) {
            if (bubble == null) showBubble()
        } else {
            removeOverlayViews()
        }
        return START_STICKY
    }

    private fun startForegroundWithNotice() {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.dlna_cast_channel_name), NotificationManager.IMPORTANCE_MIN),
            )
        }
        val launch = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 1, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        val notification: Notification =
            NotificationCompat
                .Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification_logo)
                .setContentTitle(getString(R.string.dlna_cast_bubble_notice))
                .setOngoing(true)
                .apply { launch?.let { setContentIntent(it) } }
                .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun overlayParams(
        width: Int,
        height: Int,
    ): WindowManager.LayoutParams =
        WindowManager
            .LayoutParams(
                width,
                height,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT,
            ).apply { gravity = Gravity.TOP or Gravity.START }

    private fun circleBackground(): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xB8000000.toInt())
        }

    private fun showBubble() {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        windowManager = wm
        val size = (52 * resources.displayMetrics.density).toInt()
        val icon =
            TextView(this).apply {
                text = "📺"
                textSize = 22f
                gravity = Gravity.CENTER
                background = circleBackground()
            }
        val params = overlayParams(size, size)
        params.x = (24 * resources.displayMetrics.density).toInt()
        params.y = (220 * resources.displayMetrics.density).toInt()
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        icon.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (!moved && kotlin.math.abs(dx) + kotlin.math.abs(dy) > 12) moved = true
                    if (moved) {
                        params.x = startX + dx
                        params.y = startY + dy
                        wm.updateViewLayout(icon, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) togglePanel()
                    true
                }
                else -> false
            }
        }
        wm.addView(icon, params)
        bubble = icon
        tickJob?.cancel()
        tickJob =
            scope.launch {
                while (true) {
                    updatePanelText()
                    delay(2_000)
                }
            }
    }

    private fun panelButton(label: String): Button =
        Button(this).apply {
            text = label
            textSize = 12f
        }

    private var panelTimes: TextView? = null

    private fun togglePanel() {
        val wm = windowManager ?: return
        val existing = panel
        if (existing != null) {
            wm.removeView(existing)
            panel = null
            panelTimes = null
            return
        }
        val times =
            TextView(this).apply {
                setTextColor(Color.WHITE)
                textSize = 13f
                gravity = Gravity.CENTER
            }
        panelTimes = times
        val controls =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
        val playing = DlnaCastManager.castPlaying.value
        controls.addView(panelButton("-10s").apply { setOnClickListener { DlnaCastManager.seekRelative(-10) } })
        controls.addView(
            panelButton(if (playing) "⏸" else "▶").apply {
                setOnClickListener {
                    DlnaCastManager.toggleCastPlayback()
                    text = if (DlnaCastManager.castPlaying.value) "⏸" else "▶"
                }
            },
        )
        controls.addView(panelButton("+10s").apply { setOnClickListener { DlnaCastManager.seekRelative(10) } })
        if (DlnaCastManager.castVolume.value >= 0) {
            controls.addView(panelButton("Vol -").apply { setOnClickListener { DlnaCastManager.setCastVolume(DlnaCastManager.castVolume.value - 5) } })
            controls.addView(panelButton("Vol +").apply { setOnClickListener { DlnaCastManager.setCastVolume(DlnaCastManager.castVolume.value + 5) } })
        }
        controls.addView(panelButton("✕").apply { setOnClickListener { DlnaCastManager.disconnect() } })
        val options =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
        options.addView(
            panelButton("Phone sound").apply {
                setOnClickListener {
                    DlnaCastManager.setPhoneMuted(!DlnaCastManager.phoneMuted.value)
                    text = if (DlnaCastManager.phoneMuted.value) "Phone muted" else "Phone sound"
                }
            },
        )
        options.addView(
            panelButton("Picture off").apply {
                setOnClickListener {
                    DlnaCastManager.setPhonePictureOff(!DlnaCastManager.phonePictureOff.value)
                }
            },
        )
        val layout =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background =
                    GradientDrawable().apply {
                        cornerRadius = 16 * resources.displayMetrics.density
                        setColor(0xD9000000.toInt())
                    }
                addView(times)
                addView(controls)
                addView(options)
            }
        val params = overlayParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT)
        params.gravity = Gravity.CENTER
        wm.addView(layout, params)
        panel = layout
        updatePanelText()
    }

    private fun updatePanelText() {
        val times = panelTimes ?: return
        val positionSeconds = DlnaCastManager.castPosition.value / 1000
        val durationSeconds = DlnaCastManager.castDuration.value / 1000
        times.text = "${formatTime(positionSeconds)} / ${formatTime(durationSeconds)}"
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

    private fun removeOverlayViews() {
        tickJob?.cancel()
        tickJob = null
        val wm = windowManager
        bubble?.let { runCatching { wm?.removeView(it) } }
        panel?.let { runCatching { wm?.removeView(it) } }
        bubble = null
        panel = null
        panelTimes = null
    }

    override fun onDestroy() {
        removeOverlayViews()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "cast_bubble"
        private const val NOTIFICATION_ID = 4211
        const val ACTION_TOGGLE = "io.github.aedev.flow.cast.OVERLAY_TOGGLE"

        /** The shade's show/hide button: a foreground-service intent is allowed from the background. */
        fun togglePendingIntent(context: Context): PendingIntent =
            PendingIntent.getForegroundService(
                context,
                9,
                Intent(context, CastBubbleService::class.java).setAction(ACTION_TOGGLE),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        fun start(context: Context) {
            runCatching {
                context.startForegroundService(Intent(context, CastBubbleService::class.java))
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, CastBubbleService::class.java))
        }

        fun isAvailable(context: Context): Boolean = Settings.canDrawOverlays(context)
    }
}
