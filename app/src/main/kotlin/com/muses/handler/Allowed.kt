package com.muses.handler

/**
 * Apps whose playback is shared while "music apps only" is on. Anything else (video apps, browsers,
 * podcasts, calls) is never read at all: this app does not even listen to those sessions.
 */
object Allowed {
    private val music = setOf(
        "com.google.android.apps.youtube.music",
        "com.spotify.music",
        "com.jio.media.jiobeats",
        "com.gaana",
        "com.bsbportal.music",
        "com.amazon.mp3",
        "com.apple.android.music",
        "deezer.android.app",
        "com.soundcloud.android",
        "com.aspiro.tidal",
        "com.moonvideo.android.resso",
        "org.videolan.vlc",
        "com.maxmusic.player",
        "com.musicplayer.blackplayerfree",
        "com.google.android.music",
        "in.krosbits.musicolet",
        "com.kapp.youtube.final",
    )

    fun isMusic(packageName: String): Boolean = packageName in music
}
