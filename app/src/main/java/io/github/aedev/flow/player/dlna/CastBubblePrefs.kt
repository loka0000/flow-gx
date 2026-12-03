package io.github.aedev.flow.player.dlna

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Persistent settings of the floating cast circle: whether it appears when a cast starts, its size
 * and its opacity. Values are applied live by [CastBubbleService] through the flows.
 */
internal object CastBubblePrefs {
    private const val FILE = "flowgx_cast_bubble"
    const val SIZE_MIN = 32
    const val SIZE_MAX = 96
    const val SIZE_DEFAULT = 52
    const val ALPHA_MIN = 20
    const val ALPHA_MAX = 100
    const val ALPHA_DEFAULT = 75

    @Volatile private var prefs: SharedPreferences? = null

    private val _enabled = MutableStateFlow(true)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _sizeDp = MutableStateFlow(SIZE_DEFAULT)
    val sizeDp: StateFlow<Int> = _sizeDp.asStateFlow()

    private val _alphaPct = MutableStateFlow(ALPHA_DEFAULT)
    val alphaPct: StateFlow<Int> = _alphaPct.asStateFlow()

    fun ensureInit(context: Context) {
        if (prefs != null) return
        synchronized(this) {
            if (prefs != null) return
            val p = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            _enabled.value = p.getBoolean("enabled", true)
            _sizeDp.value = p.getInt("size_dp", SIZE_DEFAULT).coerceIn(SIZE_MIN, SIZE_MAX)
            _alphaPct.value = p.getInt("alpha_pct", ALPHA_DEFAULT).coerceIn(ALPHA_MIN, ALPHA_MAX)
            prefs = p
        }
    }

    fun setEnabled(value: Boolean) {
        _enabled.value = value
        prefs?.edit()?.putBoolean("enabled", value)?.apply()
    }

    fun setSizeDp(value: Int) {
        val v = value.coerceIn(SIZE_MIN, SIZE_MAX)
        _sizeDp.value = v
        prefs?.edit()?.putInt("size_dp", v)?.apply()
    }

    fun setAlphaPct(value: Int) {
        val v = value.coerceIn(ALPHA_MIN, ALPHA_MAX)
        _alphaPct.value = v
        prefs?.edit()?.putInt("alpha_pct", v)?.apply()
    }
}
