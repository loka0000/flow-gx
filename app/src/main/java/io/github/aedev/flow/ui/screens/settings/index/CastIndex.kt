package io.github.aedev.flow.ui.screens.settings.index

import io.github.aedev.flow.R
import io.github.aedev.flow.ui.components.settings.SettingEntry
import io.github.aedev.flow.ui.components.settings.SettingsDestination

internal object CastIndex {
    private val page = SettingsDestination.CAST

    private fun entry(
        key: String,
        title: Int,
        summary: Int? = null,
    ) = SettingEntry(
        key = "cast.$key",
        title = title,
        summary = summary,
        section = R.string.settings_cast_title,
        destination = page,
    )

    val bubble = entry("bubble", R.string.settings_cast_bubble_title, R.string.settings_cast_bubble_summary)
    val overlay = entry("overlay", R.string.settings_cast_overlay_title)
    val size = entry("size", R.string.settings_cast_size_title, R.string.settings_cast_size_summary)
    val opacity = entry("opacity", R.string.settings_cast_opacity_title, R.string.settings_cast_opacity_summary)

    val log = entry("log", R.string.settings_cast_log_title, R.string.settings_cast_log_summary)

    val all = listOf(bubble, overlay, size, opacity, log)
}
