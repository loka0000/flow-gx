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
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.app.NotificationCompat
import io.github.aedev.flow.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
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
        // Foreground first: a failed overlay attach must never leave the service without a notice.
        startForegroundWithNotice()
        if (Settings.canDrawOverlays(this) && DlnaCastManager.bubbleVisible.value) {
            if (bubble == null) runCatching { showBubble() }.onFailure { Log.w("CastBubbleService", "overlay attach failed: ${it.message}") }
        } else {
            removeOverlayViews()
        }
        // gx6: refresh the notice AFTER the overlay views settle so it tells the truth about
        // whether the remote is actually floating.
        startForegroundWithNotice()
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
        val floating = bubble != null
        val wantsBubbleButNoPermission = !Settings.canDrawOverlays(this) && DlnaCastManager.bubbleVisible.value
        val builder =
            NotificationCompat
                .Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification_logo)
                .setOngoing(true)
        when {
            floating -> {
                builder
                    .setContentTitle(getString(R.string.dlna_cast_bubble_notice))
                    .apply { launch?.let { setContentIntent(it) } }
            }
            wantsBubbleButNoPermission -> {
                // Honest state: the remote cannot float without the draw-over-apps grant;
                // tapping the notice opens the permission screen.
                val overlaySettings =
                    PendingIntent.getActivity(
                        this,
                        2,
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            android.net.Uri.parse("package:$packageName"),
                        ),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )
                builder
                    .setContentTitle(getString(R.string.dlna_cast_bubble_notice_permission))
                    .setContentText(getString(R.string.dlna_cast_bubble_notice_permission_hint))
                    .setContentIntent(overlaySettings)
            }
            else -> {
                builder
                    .setContentTitle(getString(R.string.dlna_cast_bubble_notice_casting))
                    .apply { launch?.let { setContentIntent(it) } }
            }
        }
        val notification: Notification = builder.build()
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

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun bubbleSizePx(): Int = dp(CastBubblePrefs.sizeDp.value)

    private var bubbleParams: WindowManager.LayoutParams? = null
    private var panelParams: WindowManager.LayoutParams? = null

    private fun showBubble() {
        CastBubblePrefs.ensureInit(this)
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        windowManager = wm
        val size = bubbleSizePx()
        val icon =
            TextView(this).apply {
                text = "📺"
                textSize = CastBubblePrefs.sizeDp.value * 0.42f
                gravity = Gravity.CENTER
                background = circleBackground()
                alpha = CastBubblePrefs.alphaPct.value / 100f
            }
        val params = overlayParams(size, size)
        params.x = dp(24)
        params.y = dp(220)
        bubbleParams = params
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
                        runCatching { wm.updateViewLayout(icon, params) }
                        placePanel()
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
                launch {
                    while (true) {
                        // gx7: pull the renderer's real position before redrawing the panel, so the
                        // time line and the bar move even if the background poll has stalled.
                        runCatching { DlnaCastManager.refreshPositionNow() }
                        delay(1_200)
                        updatePanel()
                        delay(800)
                    }
                }
                launch { DlnaCastManager.castVolume.collect { updatePanel() } }
                launch { DlnaCastManager.castPlaying.collect { updatePanel() } }
                launch { combine(CastBubblePrefs.sizeDp, CastBubblePrefs.alphaPct) { _, _ -> Unit }.collect { applyBubbleStyle() } }
            }
    }

    /** Applies the saved size and opacity to the live circle, and keeps an open panel next to it. */
    private fun applyBubbleStyle() {
        val view = bubble as? TextView ?: return
        val params = bubbleParams ?: return
        val size = bubbleSizePx()
        params.width = size
        params.height = size
        view.textSize = CastBubblePrefs.sizeDp.value * 0.42f
        view.alpha = CastBubblePrefs.alphaPct.value / 100f
        runCatching { windowManager?.updateViewLayout(view, params) }
        placePanel()
    }

    private fun panelButton(label: String): Button =
        Button(this).apply {
            text = label
            textSize = 11f
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(4), 0, dp(4), 0)
        }

    private fun weighted(): LinearLayout.LayoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)

    private fun label(text: String): TextView =
        TextView(this).apply {
            this.text = text
            setTextColor(Color.WHITE)
            textSize = 12f
        }

    private var panelTimes: TextView? = null
    private var panelPosition: SeekBar? = null
    private var panelVolume: SeekBar? = null
    private var panelVolumeLabel: TextView? = null
    private var panelPlayButton: Button? = null
    private var scrubbingPosition = false
    private var scrubbingVolume = false

    private fun closePanel() {
        val wm = windowManager
        panel?.let { runCatching { wm?.removeView(it) } }
        panel = null
        panelParams = null
        panelTimes = null
        panelPosition = null
        panelVolume = null
        panelVolumeLabel = null
        panelPlayButton = null
        scrubbingPosition = false
        scrubbingVolume = false
    }

    private fun seekBar(
        max: Int,
        onStart: () -> Unit = {},
        onChange: (Int) -> Unit = {},
        onCommit: (Int) -> Unit,
    ): SeekBar =
        SeekBar(this).apply {
            this.max = max
            setOnSeekBarChangeListener(
                object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(
                        seekBar: SeekBar,
                        progress: Int,
                        fromUser: Boolean,
                    ) {
                        if (fromUser) onChange(progress)
                    }

                    override fun onStartTrackingTouch(seekBar: SeekBar) = onStart()

                    override fun onStopTrackingTouch(seekBar: SeekBar) = onCommit(seekBar.progress)
                },
            )
        }

    private fun togglePanel() {
        val wm = windowManager ?: return
        if (panel != null) {
            closePanel()
            return
        }
        val times =
            TextView(this).apply {
                setTextColor(Color.WHITE)
                textSize = 13f
                gravity = Gravity.CENTER
            }
        panelTimes = times
        val position =
            seekBar(
                max = 1,
                onStart = { scrubbingPosition = true },
                onChange = { p -> times.text = "${formatTime(p.toLong())} / ${formatTime(DlnaCastManager.castDuration.value / 1000)}" },
                onCommit = { p ->
                    DlnaCastManager.castSeekTo(p.toLong() * 1000)
                    scrubbingPosition = false
                },
            )
        panelPosition = position

        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        controls.addView(panelButton("-10s").apply { setOnClickListener { DlnaCastManager.seekRelative(-10) } }, weighted())
        val playButton =
            panelButton(if (DlnaCastManager.castPlaying.value) "⏸" else "▶").apply {
                setOnClickListener { DlnaCastManager.toggleCastPlayback() }
            }
        panelPlayButton = playButton
        controls.addView(playButton, weighted())
        controls.addView(panelButton("+10s").apply { setOnClickListener { DlnaCastManager.seekRelative(10) } }, weighted())
        controls.addView(
            panelButton("Stop").apply {
                setTextColor(0xFFFF6B6B.toInt())
                setOnClickListener { DlnaCastManager.disconnect() }
            },
            weighted(),
        )

        val volumeLabel = label("TV volume")
        panelVolumeLabel = volumeLabel
        val volume =
            seekBar(
                max = 100,
                onStart = { scrubbingVolume = true },
                onChange = { p -> volumeLabel.text = "TV volume: $p" },
                onCommit = { p ->
                    DlnaCastManager.setCastVolume(p)
                    scrubbingVolume = false
                },
            )
        panelVolume = volume
        val volumeButtons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        volumeButtons.addView(
            panelButton("Vol -").apply { setOnClickListener { DlnaCastManager.setCastVolume(DlnaCastManager.castVolume.value - 1) } },
            weighted(),
        )
        volumeButtons.addView(panelButton("Mute").apply { setOnClickListener { DlnaCastManager.toggleCastMute() } }, weighted())
        volumeButtons.addView(
            panelButton("Vol +").apply { setOnClickListener { DlnaCastManager.setCastVolume(DlnaCastManager.castVolume.value + 1) } },
            weighted(),
        )

        val options = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        options.addView(
            panelButton(if (DlnaCastManager.phoneMuted.value) "Phone muted" else "Phone sound").apply {
                setOnClickListener {
                    DlnaCastManager.setPhoneMuted(!DlnaCastManager.phoneMuted.value)
                    text = if (DlnaCastManager.phoneMuted.value) "Phone muted" else "Phone sound"
                }
            },
            weighted(),
        )
        options.addView(
            panelButton("Picture off").apply {
                setOnClickListener { DlnaCastManager.setPhonePictureOff(!DlnaCastManager.phonePictureOff.value) }
            },
            weighted(),
        )

        val sizeLabel = label("Circle size: ${CastBubblePrefs.sizeDp.value}")
        val sizeBar =
            seekBar(
                max = CastBubblePrefs.SIZE_MAX - CastBubblePrefs.SIZE_MIN,
                onChange = { p ->
                    CastBubblePrefs.setSizeDp(p + CastBubblePrefs.SIZE_MIN)
                    sizeLabel.text = "Circle size: ${p + CastBubblePrefs.SIZE_MIN}"
                },
                onCommit = {},
            ).apply { progress = CastBubblePrefs.sizeDp.value - CastBubblePrefs.SIZE_MIN }
        val alphaLabel = label("Circle opacity: ${CastBubblePrefs.alphaPct.value}%")
        val alphaBar =
            seekBar(
                max = CastBubblePrefs.ALPHA_MAX - CastBubblePrefs.ALPHA_MIN,
                onChange = { p ->
                    CastBubblePrefs.setAlphaPct(p + CastBubblePrefs.ALPHA_MIN)
                    alphaLabel.text = "Circle opacity: ${p + CastBubblePrefs.ALPHA_MIN}%"
                },
                onCommit = {},
            ).apply { progress = CastBubblePrefs.alphaPct.value - CastBubblePrefs.ALPHA_MIN }

        val layout =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background =
                    GradientDrawable().apply {
                        cornerRadius = 16 * resources.displayMetrics.density
                        setColor(0xE6000000.toInt())
                    }
                addView(times)
                addView(position)
                addView(controls)
                addView(volumeLabel)
                addView(volume)
                addView(volumeButtons)
                addView(options)
                addView(sizeLabel)
                addView(sizeBar)
                addView(alphaLabel)
                addView(alphaBar)
            }
        val params = overlayParams(dp(290), WindowManager.LayoutParams.WRAP_CONTENT)
        panelParams = params
        panel = layout
        updatePanel()
        placePanel()
        wm.addView(layout, params)
    }

    /** Puts the panel right beside the circle: to its right, or to its left when there is no room. */
    private fun placePanel() {
        val wm = windowManager ?: return
        val view = panel ?: return
        val params = panelParams ?: return
        val circle = bubbleParams ?: return
        val dm = resources.displayMetrics
        view.measure(
            View.MeasureSpec.makeMeasureSpec(dm.widthPixels, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(dm.heightPixels, View.MeasureSpec.AT_MOST),
        )
        val width = view.measuredWidth
        val height = view.measuredHeight
        val gap = dp(8)
        var x = circle.x + bubbleSizePx() + gap
        if (x + width > dm.widthPixels) x = circle.x - width - gap
        x = x.coerceIn(0, maxOf(0, dm.widthPixels - width))
        val y = circle.y.coerceIn(0, maxOf(0, dm.heightPixels - height))
        params.x = x
        params.y = y
        if (view.isAttachedToWindow) runCatching { wm.updateViewLayout(view, params) }
    }

    private fun updatePanel() {
        val positionSeconds = DlnaCastManager.castPosition.value / 1000
        val durationSeconds = DlnaCastManager.castDuration.value / 1000
        if (!scrubbingPosition) {
            panelTimes?.text = "${formatTime(positionSeconds)} / ${formatTime(durationSeconds)}"
            panelPosition?.let {
                it.max = durationSeconds.toInt().coerceAtLeast(1)
                it.progress = positionSeconds.toInt().coerceIn(0, it.max)
            }
        }
        panelPlayButton?.text = if (DlnaCastManager.castPlaying.value) "⏸" else "▶"
        val volume = DlnaCastManager.castVolume.value
        panelVolume?.isEnabled = volume >= 0
        if (!scrubbingVolume) {
            panelVolumeLabel?.text = if (volume >= 0) "TV volume: $volume" else "TV volume: not reported by the TV"
            if (volume >= 0) panelVolume?.progress = volume
        }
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
        closePanel()
        val wm = windowManager
        bubble?.let { runCatching { wm?.removeView(it) } }
        bubble = null
        bubbleParams = null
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
