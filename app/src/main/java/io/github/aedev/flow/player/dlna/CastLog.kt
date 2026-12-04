package io.github.aedev.flow.player.dlna

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * gx8: a small text log of the DLNA exchange (seek requests, the TV's raw answers, the proxy's
 * range requests). It lives in the cache folder and is shared from Settings > TV casting, so a
 * seek the TV ignores can be proven from a file instead of guessed at.
 */
internal object CastLog {
    private const val MAX_BYTES = 400_000L
    private var file: File? = null
    private val clock = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun init(context: Context) {
        if (file != null) return
        runCatching {
            val dir = File(context.applicationContext.cacheDir, "castlog").apply { mkdirs() }
            file = File(dir, "cast-log.txt")
        }
    }

    fun file(context: Context): File? {
        init(context)
        return file?.takeIf { it.exists() && it.length() > 0 }
    }

    fun clear() {
        runCatching { file?.delete() }
    }

    @Synchronized
    fun i(
        tag: String,
        message: String,
    ) {
        Log.i(tag, message)
        write(tag, message)
    }

    @Synchronized
    fun w(
        tag: String,
        message: String,
    ) {
        Log.w(tag, message)
        write(tag, message)
    }

    private fun write(
        tag: String,
        message: String,
    ) {
        val target = file ?: return
        runCatching {
            if (target.length() > MAX_BYTES) target.writeText("")
            target.appendText("${clock.format(Date())} $tag $message\n")
        }
    }
}
