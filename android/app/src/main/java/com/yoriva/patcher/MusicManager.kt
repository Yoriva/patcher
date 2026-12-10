package com.yoriva.patcher

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Foreground-only background music: a single bundled track at low volume.
 * Plays only while the app window is in the foreground (activity resumed);
 * pauses automatically when the app goes to the background. No service and
 * no notification are used, since playback never continues in the background.
 */
class MusicManager(
    private val app: Application,
    private val scope: CoroutineScope,
) {
    companion object {
        const val TRACK_ASSET = "music/suzuki_smiley_instrumental.mp3"
        const val TRACK_TITLE = "Where Is Smiley? (Instrumental)"
        const val TRACK_ARTIST = "Serani Poji"
        const val VOLUME = 0.15f
    }

    private val prefs = app.getSharedPreferences("music_prefs", Context.MODE_PRIVATE)

    private val _enabled = MutableStateFlow(prefs.getBoolean("enabled", true))
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _playing = MutableStateFlow(false)
    val playing: StateFlow<Boolean> = _playing.asStateFlow()

    private val _cover = MutableStateFlow<Bitmap?>(null)
    val cover: StateFlow<Bitmap?> = _cover.asStateFlow()

    private var player: MediaPlayer? = null
    private var prepared = false
    private var foreground = false
    private var userPaused = false
    private var hasFocus = false
    private var focusRequest: AudioFocusRequest? = null

    private val audioManager =
        app.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasFocus = true
                syncPlayback()
            }
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                hasFocus = false
                pausePlayer()
            }
        }
    }

    init {
        scope.launch(Dispatchers.IO) { loadCover() }
    }

    private suspend fun loadCover() {
        val bitmap = withContext(Dispatchers.IO) {
            runCatching {
                app.assets.openFd(TRACK_ASSET).use { afd ->
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                        val art = retriever.embeddedPicture
                        if (art != null) BitmapFactory.decodeByteArray(art, 0, art.size) else null
                    } finally {
                        retriever.release()
                    }
                }
            }.getOrNull()
        }
        _cover.value = bitmap
    }

    fun setEnabled(value: Boolean) {
        if (_enabled.value == value) return
        _enabled.value = value
        prefs.edit().putBoolean("enabled", value).apply()
        if (value) {
            userPaused = false
            requestFocus()
        } else {
            pausePlayer()
            abandonFocus()
        }
        syncPlayback()
    }

    fun togglePlayback() {
        if (!_enabled.value) return
        userPaused = !userPaused
        if (!userPaused) requestFocus() else pausePlayer()
        syncPlayback()
    }

    fun onForeground() {
        foreground = true
        if (_enabled.value && !userPaused) requestFocus()
        syncPlayback()
    }

    fun onBackground() {
        foreground = false
        pausePlayer()
    }

    fun release() {
        abandonFocus()
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        prepared = false
        _playing.value = false
    }

    private fun ensurePlayer() {
        if (player != null) return
        val mp = MediaPlayer()
        mp.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build(),
        )
        mp.isLooping = true
        mp.setVolume(VOLUME, VOLUME)
        mp.setOnPreparedListener {
            prepared = true
            syncPlayback()
        }
        mp.setOnErrorListener { _, _, _ ->
            prepared = false
            _playing.value = false
            true
        }
        runCatching {
            app.assets.openFd(TRACK_ASSET).use { afd ->
                mp.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            }
            mp.prepareAsync()
            player = mp
        }.onFailure {
            runCatching { mp.release() }
        }
    }

    private fun requestFocus() {
        if (hasFocus) return
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setOnAudioFocusChangeListener(focusChangeListener)
            .build()
        focusRequest = request
        val result = audioManager.requestAudioFocus(request)
        hasFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonFocus() {
        focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        focusRequest = null
        hasFocus = false
    }

    private fun syncPlayback() {
        if (!_enabled.value || !foreground || userPaused || !hasFocus) {
            pausePlayer()
            return
        }
        ensurePlayer()
        val mp = player ?: return
        if (prepared && !mp.isPlaying) {
            runCatching { mp.start() }
            _playing.value = true
        }
    }

    private fun pausePlayer() {
        val mp = player
        if (mp != null && prepared) {
            runCatching { if (mp.isPlaying) mp.pause() }
        }
        _playing.value = false
    }
}
