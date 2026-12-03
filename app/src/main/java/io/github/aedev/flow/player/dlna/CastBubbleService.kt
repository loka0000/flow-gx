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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * The floating cast remote as a system overlay, so it stays on screen over other apps while the
 * TV plays. A draggable circle; tapping it toggles a small panel with the same controls as the
 * shade notification. Runs as a foreground service only while casting and only when the user has
 * granted "draw over other apps"; without that permission the in-player bubble is the fallback.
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
        startForegroundWithNotice()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (bubble == null) showBubble()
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
            setColor(0xB8000000)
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
                    syncBlackCover()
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
    private var blackCover: View? = null

    /** Picture-off while the overlay bubble is up: a black, touch-through cover over everything. */
    private fun syncBlackCover() {
        val wm = windowManager ?: return
        val want = DlnaCastManager.phonePictureOff.value
        if (want && blackCover == null) {
            val cover =
                View(this).apply {
                    setBackgroundColor(Color.BLACK)
                }
            val params =
                WindowManager
                    .LayoutParams(
                        WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                        PixelFormat.OPAQUE,
                    ).apply { gravity = Gravity.TOP or Gravity.START }
            wm.addView(cover, params)
            blackCover = cover
        } else if (!want) {
            blackCover?.let { runCatching { wm.removeView(it) } }
            blackCover = null
        }
    }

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
                        setColor(0xD9000000)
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

    override fun onDestroy() {
        tickJob?.cancel()
        val wm = windowManager
        bubble?.let { runCatching { wm?.removeView(it) } }
        panel?.let { runCatching { wm?.removeView(it) } }
        blackCover?.let { runCatching { wm?.removeView(it) } }
        bubble = null
        panel = null
        panelTimes = null
        blackCover = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "cast_bubble"
        private const val NOTIFICATION_ID = 4211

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
