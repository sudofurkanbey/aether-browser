package com.aether.browser.core.player

import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.ViewGroup
import android.widget.FrameLayout
import com.aether.browser.core.network.AetherTunnelState
import kotlin.math.max
import kotlin.math.min

/**
 * Native hardware-accelerated local MediaPlayer + TextureView bridge
 * for Aether's in-app Downloads & Vault player.
 */
class AetherLocalVideoPlayer(private val appContext: Context) : TextureView.SurfaceTextureListener {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val container = FrameLayout(appContext).apply {
        setBackgroundColor(0xFF000000.toInt())
    }
    private val textureView = TextureView(appContext).apply {
        surfaceTextureListener = this@AetherLocalVideoPlayer
    }

    init {
        container.addView(
            textureView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        )
    }

    private var surfaceTexture: SurfaceTexture? = null
    private var surface: Surface? = null
    private var mediaPlayer: MediaPlayer? = null

    @Volatile
    private var isPrepared = false
    @Volatile
    private var isCompleted = false
    @Volatile
    private var isMuted = false
    @Volatile
    private var fitCover = false
    @Volatile
    private var currentSpeed = 1.0f
    @Volatile
    private var videoWidth = 0
    @Volatile
    private var videoHeight = 0
    @Volatile
    private var cachedDurationMs = 0
    @Volatile
    private var lastError: String? = null

    private var pendingSource: Pair<String, Boolean>? = null
    private var onPreparedCb: ((Int, Int, Int) -> Unit)? = null
    private var onErrorCb: ((String) -> Unit)? = null

    fun getView(): FrameLayout = container

    fun attachForPlatformView(): FrameLayout {
        (container.parent as? ViewGroup)?.removeView(container)
        container.post { updateVideoTransform() }
        return container
    }

    fun loadSource(
        uriOrPath: String,
        isContentUri: Boolean,
        onPrepared: ((durationMs: Int, w: Int, h: Int) -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ) {
        mainHandler.post {
            onPreparedCb = onPrepared
            onErrorCb = onError
            lastError = null
            isPrepared = false
            isCompleted = false
            cachedDurationMs = 0
            videoWidth = 0
            videoHeight = 0

            val st = textureView.surfaceTexture
            if (st == null) {
                pendingSource = Pair(uriOrPath, isContentUri)
                return@post
            }
            surfaceTexture = st
            pendingSource = null
            startMediaPlayer(uriOrPath, isContentUri, st)
        }
    }

    private fun startMediaPlayer(uriOrPath: String, isContentUri: Boolean, st: SurfaceTexture) {
        releaseInternalPlayerOnly()
        try {
            val s = Surface(st)
            surface = s
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                setSurface(s)
                setScreenOnWhilePlaying(true)
                if (isContentUri) {
                    setDataSource(appContext, Uri.parse(uriOrPath))
                } else {
                    setDataSource(uriOrPath)
                }
                setOnPreparedListener { player ->
                    isPrepared = true
                    isCompleted = false
                    cachedDurationMs = player.duration.coerceAtLeast(0)
                    this@AetherLocalVideoPlayer.videoWidth = player.videoWidth
                    this@AetherLocalVideoPlayer.videoHeight = player.videoHeight
                    if (isMuted) {
                        player.setVolume(0f, 0f)
                    } else {
                        player.setVolume(1f, 1f)
                    }
                    updateVideoTransform()
                    applySpeedInternal(player, currentSpeed, startIfPaused = false)
                    player.start()
                    onPreparedCb?.invoke(
                        cachedDurationMs,
                        this@AetherLocalVideoPlayer.videoWidth,
                        this@AetherLocalVideoPlayer.videoHeight
                    )
                }
                setOnVideoSizeChangedListener { _, w, h ->
                    this@AetherLocalVideoPlayer.videoWidth = w
                    this@AetherLocalVideoPlayer.videoHeight = h
                    updateVideoTransform()
                }
                setOnCompletionListener {
                    isCompleted = true
                }
                setOnErrorListener { _, what, extra ->
                    val isTr = AetherTunnelState.isTurkish(appContext)
                    val msg = if (isTr) "Oynatma hatası ($what / $extra)" else "Playback error ($what / $extra)"
                    lastError = msg
                    isPrepared = false
                    onErrorCb?.invoke(msg)
                    true
                }
                prepareAsync()
            }
            mediaPlayer = mp
        } catch (e: Exception) {
            val isTr = AetherTunnelState.isTurkish(appContext)
            val msg = e.localizedMessage ?: if (isTr) "Video açılamadı" else "Unable to open video"
            lastError = msg
            isPrepared = false
            onErrorCb?.invoke(msg)
        }
    }

    fun play() {
        mainHandler.post {
            val mp = mediaPlayer ?: return@post
            if (isPrepared && !mp.isPlaying) {
                if (isCompleted) {
                    mp.seekTo(0)
                    isCompleted = false
                }
                mp.start()
            }
        }
    }

    fun pause() {
        mainHandler.post {
            val mp = mediaPlayer ?: return@post
            if (isPrepared && mp.isPlaying) {
                mp.pause()
            }
        }
    }

    fun seekTo(positionMs: Int) {
        mainHandler.post {
            val mp = mediaPlayer ?: return@post
            if (isPrepared) {
                val target = positionMs.coerceIn(0, cachedDurationMs.coerceAtLeast(0))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    mp.seekTo(target.toLong(), MediaPlayer.SEEK_CLOSEST_SYNC)
                } else {
                    mp.seekTo(target)
                }
                isCompleted = false
            }
        }
    }

    fun setSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.25f, 3.0f)
        currentSpeed = clamped
        mainHandler.post {
            val mp = mediaPlayer ?: return@post
            if (isPrepared) {
                applySpeedInternal(mp, clamped, startIfPaused = false)
            }
        }
    }

    private fun applySpeedInternal(mp: MediaPlayer, speed: Float, startIfPaused: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        try {
            val wasPlaying = mp.isPlaying
            val params = mp.playbackParams
            params.speed = speed
            mp.playbackParams = params
            if (!wasPlaying && !startIfPaused && mp.isPlaying) {
                mp.pause()
            }
        } catch (_: Exception) {
        }
    }

    fun setMuted(muted: Boolean) {
        isMuted = muted
        mainHandler.post {
            val mp = mediaPlayer ?: return@post
            try {
                if (muted) mp.setVolume(0f, 0f) else mp.setVolume(1f, 1f)
            } catch (_: Exception) {
            }
        }
    }

    fun setFitCover(cover: Boolean) {
        fitCover = cover
        mainHandler.post {
            updateVideoTransform()
        }
    }

    fun getStateMap(): Map<String, Any> {
        val mp = mediaPlayer
        val playing = try {
            mp != null && isPrepared && mp.isPlaying
        } catch (_: Exception) {
            false
        }
        val posMs = try {
            if (mp != null && isPrepared) mp.currentPosition.coerceAtLeast(0) else 0
        } catch (_: Exception) {
            0
        }
        return mapOf(
            "isPrepared" to isPrepared,
            "isPlaying" to playing,
            "positionMs" to posMs,
            "durationMs" to cachedDurationMs,
            "videoWidth" to videoWidth,
            "videoHeight" to videoHeight,
            "speed" to currentSpeed.toDouble(),
            "isMuted" to isMuted,
            "isCompleted" to isCompleted,
            "errorMessage" to (lastError ?: "")
        )
    }

    fun releasePlayer() {
        mainHandler.post {
            pendingSource = null
            onPreparedCb = null
            onErrorCb = null
            releaseInternalPlayerOnly()
            isPrepared = false
            isCompleted = false
            lastError = null
            cachedDurationMs = 0
            videoWidth = 0
            videoHeight = 0
            currentSpeed = 1.0f
            isMuted = false
            fitCover = false
        }
    }

    private fun releaseInternalPlayerOnly() {
        try {
            mediaPlayer?.reset()
        } catch (_: Exception) {
        }
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
        try {
            surface?.release()
        } catch (_: Exception) {
        }
        surface = null
    }

    private fun updateVideoTransform() {
        val viewW = textureView.width.toFloat()
        val viewH = textureView.height.toFloat()
        if (viewW <= 0f || viewH <= 0f || videoWidth <= 0 || videoHeight <= 0) {
            textureView.setTransform(null)
            return
        }
        val viewAspect = viewW / viewH
        val videoAspect = videoWidth.toFloat() / videoHeight.toFloat()
        val scaleX: Float
        val scaleY: Float
        if (fitCover) {
            if (videoAspect > viewAspect) {
                scaleX = videoAspect / viewAspect
                scaleY = 1f
            } else {
                scaleX = 1f
                scaleY = viewAspect / videoAspect
            }
        } else {
            if (videoAspect > viewAspect) {
                scaleX = 1f
                scaleY = viewAspect / videoAspect
            } else {
                scaleX = videoAspect / viewAspect
                scaleY = 1f
            }
        }
        val matrix = Matrix()
        matrix.setScale(
            max(0.01f, scaleX),
            max(0.01f, scaleY),
            viewW / 2f,
            viewH / 2f
        )
        textureView.setTransform(matrix)
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        surfaceTexture = surface
        updateVideoTransform()
        val pending = pendingSource
        if (pending != null) {
            pendingSource = null
            startMediaPlayer(pending.first, pending.second, surface)
        }
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        updateVideoTransform()
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        releaseInternalPlayerOnly()
        surfaceTexture = null
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
}
