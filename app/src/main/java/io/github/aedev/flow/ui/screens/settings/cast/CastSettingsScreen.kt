package io.github.aedev.flow.ui.screens.settings.cast

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.aedev.flow.R
import androidx.core.content.FileProvider
import android.widget.Toast
import io.github.aedev.flow.player.dlna.CastBubblePrefs
import io.github.aedev.flow.player.dlna.CastLog
import io.github.aedev.flow.player.dlna.DlnaCastManager
import io.github.aedev.flow.ui.components.settings.SettingsPage
import io.github.aedev.flow.ui.components.settings.nav
import io.github.aedev.flow.ui.components.settings.slider
import io.github.aedev.flow.ui.components.settings.switch
import io.github.aedev.flow.ui.screens.settings.index.CastIndex

/** The floating remote circle for TV casting: on or off, permission, size and opacity. */
@Composable
internal fun CastSettingsScreen(
    onBack: (() -> Unit)?,
    highlight: String?,
) {
    val context = LocalContext.current
    remember(context) { CastBubblePrefs.ensureInit(context) }
    val enabled by CastBubblePrefs.enabled.collectAsStateWithLifecycle()
    val sizeDp by CastBubblePrefs.sizeDp.collectAsStateWithLifecycle()
    val alphaPct by CastBubblePrefs.alphaPct.collectAsStateWithLifecycle()
    var granted by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) granted = Settings.canDrawOverlays(context)
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val allowedText = stringResource(R.string.settings_cast_overlay_allowed)
    val notAllowedText = stringResource(R.string.settings_cast_overlay_not_allowed)

    SettingsPage(
        title = stringResource(R.string.settings_cast_title),
        onBack = onBack,
        highlight = highlight,
    ) {
        group(key = "cast.circle", header = R.string.settings_cast_title, footer = R.string.settings_cast_footer) {
            switch(
                CastIndex.bubble,
                checked = enabled,
                onCheckedChange = {
                    CastBubblePrefs.setEnabled(it)
                    DlnaCastManager.setBubbleVisible(it)
                },
            )
            nav(
                CastIndex.overlay,
                value = if (granted) allowedText else notAllowedText,
                showChevron = false,
                onClick = {
                    val intent =
                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(intent) }
                },
            )
            slider(
                CastIndex.size,
                value = sizeDp.toFloat(),
                onValueCommitted = { CastBubblePrefs.setSizeDp(it.toInt()) },
                valueRange = CastBubblePrefs.SIZE_MIN.toFloat()..CastBubblePrefs.SIZE_MAX.toFloat(),
                valueLabel = { it.toInt().toString() },
            )
            slider(
                CastIndex.opacity,
                value = alphaPct.toFloat(),
                onValueCommitted = { CastBubblePrefs.setAlphaPct(it.toInt()) },
                valueRange = CastBubblePrefs.ALPHA_MIN.toFloat()..CastBubblePrefs.ALPHA_MAX.toFloat(),
                valueLabel = { it.toInt().toString() + "%" },
            )
            nav(
                CastIndex.log,
                showChevron = false,
                onClick = {
                    val logFile = CastLog.file(context)
                    if (logFile == null) {
                        Toast.makeText(context, R.string.settings_cast_log_empty, Toast.LENGTH_LONG).show()
                    } else {
                        runCatching {
                            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", logFile)
                            val send =
                                Intent(Intent.ACTION_SEND)
                                    .setType("text/plain")
                                    .putExtra(Intent.EXTRA_STREAM, uri)
                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            context.startActivity(
                                Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }
                    }
                },
            )
        }
    }
}
