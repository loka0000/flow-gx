package io.github.aedev.flow.player.dlna

import android.content.Context
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat

/**
 * A media session that fronts the TV while casting. It gives the shade's media card a draggable
 * seek bar (from playback state position). It is deliberately NOT a remote-volume session: the
 * phone's volume keys keep controlling the phone. TV volume lives in the volume notification and
 * the on-screen panel. No player sits behind it; every callback is forwarded to [DlnaCastManager].
 */
internal object CastMediaSession {
    private var session: MediaSessionCompat? = null

    val token: MediaSessionCompat.Token? get() = session?.sessionToken

    fun start(
        context: Context,
        title: String,
    ) {
        val newSession = MediaSessionCompat(context, "FlowGXCast")
        session = newSession
        newSession.setCallback(
            object : MediaSessionCompat.Callback() {
                override fun onPlay() = DlnaCastManager.resume()

                override fun onPause() = DlnaCastManager.pause()

                override fun onSeekTo(pos: Long) = DlnaCastManager.castSeekTo(pos)

                override fun onFastForward() = DlnaCastManager.seekRelative(10)

                override fun onRewind() = DlnaCastManager.seekRelative(-10)

                override fun onStop() = DlnaCastManager.disconnect()
            },
        )
        newSession.setMetadata(
            MediaMetadataCompat
                .Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
                .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE, title)
                .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, "Flow GX")
                .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, DlnaCastManager.castDuration.value)
                .build(),
        )
        newSession.isActive = true
        update()
    }

    /** Pushes the latest position/play state/volume into the session; called from the cast tick. */
    fun update() {
        val s = session ?: return
        val playing = DlnaCastManager.castPlaying.value
        val position = DlnaCastManager.castPosition.value
        val duration = DlnaCastManager.castDuration.value
        s.setPlaybackState(
            PlaybackStateCompat
                .Builder()
                .setActions(
                    PlaybackStateCompat.ACTION_PLAY or
                        PlaybackStateCompat.ACTION_PAUSE or
                        PlaybackStateCompat.ACTION_PLAY_PAUSE or
                        PlaybackStateCompat.ACTION_SEEK_TO or
                        PlaybackStateCompat.ACTION_FAST_FORWARD or
                        PlaybackStateCompat.ACTION_REWIND or
                        PlaybackStateCompat.ACTION_STOP,
                ).setState(
                    if (playing) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED,
                    position,
                    if (playing) 1.0f else 0.0f,
                ).setBufferedPosition(duration)
                .build(),
        )
    }

    fun stop() {
        session?.isActive = false
        session?.release()
        session = null
    }
}
