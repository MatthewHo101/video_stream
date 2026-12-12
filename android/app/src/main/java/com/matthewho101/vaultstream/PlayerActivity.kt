package com.matthewho101.vaultstream

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.transition.TransitionManager
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.matthewho101.vaultstream.databinding.ActivityPlayerBinding

@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlayerBinding
    private lateinit var prefs: PrefsStore
    private var player: ExoPlayer? = null
    private var savedPositionMs: Long = 0L

    private lateinit var streamUrl: String
    private var subtitleUrl: String? = null
    private lateinit var mimeType: String
    private var baseUrl: String = ""
    private var relPath: String = ""
    private var streamToken: String? = null
    private var isVideo: Boolean = true

    private var skipSeconds: Int = 10
    private var currentQuality: String = "original"
    private var lastSkipSide: Int = 0 // -1 left, +1 right
    private var lastSkipTimeMs: Long = 0L
    private var accumulatedSkipSeconds: Int = 0
    private val overlayHandler = Handler(Looper.getMainLooper())
    private val hideOverlayRunnable = Runnable {
        binding.skipLeftOverlay.visibility = View.GONE
        binding.skipRightOverlay.visibility = View.GONE
        accumulatedSkipSeconds = 0
        lastSkipSide = 0
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = PrefsStore(this)
        skipSeconds = prefs.getSkipSeconds()
        currentQuality = prefs.getPlaybackQuality()

        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "Video" }
        streamUrl = intent.getStringExtra(EXTRA_STREAM_URL).orEmpty()
        subtitleUrl = intent.getStringExtra(EXTRA_SUBTITLE_URL)
        mimeType = intent.getStringExtra(EXTRA_MIME_TYPE).orEmpty().ifBlank { "video/*" }
        baseUrl = intent.getStringExtra(EXTRA_BASE_URL).orEmpty()
        relPath = intent.getStringExtra(EXTRA_REL_PATH).orEmpty()
        streamToken = intent.getStringExtra(EXTRA_STREAM_TOKEN)
        isVideo = intent.getBooleanExtra(EXTRA_IS_VIDEO, true)

        if (streamUrl.isBlank()) {
            finish()
            return
        }

        if (savedInstanceState != null) {
            savedPositionMs = savedInstanceState.getLong(KEY_POSITION_MS, 0L)
        }

        binding.titleText.text = title
        updateSkipSettingsLabel()
        updateQualityButtonLabel()

        val canChooseQuality = isVideo && baseUrl.isNotBlank() && relPath.isNotBlank()
        binding.qualityBtn.visibility = if (canChooseQuality) View.VISIBLE else View.GONE

        binding.backBtn.setOnClickListener { finish() }
        binding.qualityBtn.setOnClickListener { showQualityDialog() }
        binding.skipSettingsBtn.setOnClickListener { showSkipSettingsDialog() }
        binding.externalPlayerBtn.setOnClickListener { launchExternalPlayer() }

        binding.playerView.setControllerVisibilityListener(
            PlayerView.ControllerVisibilityListener { visibility ->
                binding.playerTopBar.visibility = visibility
                updateVideoInsets(visibility == View.VISIBLE)
            },
        )

        val gestureDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    if (binding.playerView.isControllerFullyVisible) {
                        binding.playerView.hideController()
                    } else {
                        binding.playerView.showController()
                    }
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    val width = binding.playerView.width.toFloat()
                    if (width <= 0f) return false
                    when {
                        e.x < width * 0.4f -> performDoubleTapSkip(forward = false)
                        e.x > width * 0.6f -> performDoubleTapSkip(forward = true)
                        else -> {
                            player?.let { exo ->
                                if (exo.isPlaying) exo.pause() else exo.play()
                            }
                        }
                    }
                    return true
                }
            },
        )

        binding.playerView.setOnTouchListener { _, event ->
            gestureDetector.onTouchEvent(event)
            true
        }
    }

    override fun onStart() {
        super.onStart()
        initPlayer()
        binding.playerTopBar.post {
            updateVideoInsets(binding.playerView.isControllerFullyVisible)
        }
    }

    override fun onStop() {
        super.onStop()
        releasePlayer()
    }

    override fun onDestroy() {
        overlayHandler.removeCallbacks(hideOverlayRunnable)
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(KEY_POSITION_MS, player?.currentPosition ?: savedPositionMs)
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()

    private fun updateVideoInsets(controlsVisible: Boolean) {
        val contentFrame = binding.playerView.findViewById<View>(
            androidx.media3.ui.R.id.exo_content_frame,
        ) ?: return
        val params = contentFrame.layoutParams as? FrameLayout.LayoutParams ?: return

        val topMargin = if (controlsVisible) {
            val barH = binding.playerTopBar.height.takeIf { it > 0 } ?: dpToPx(48)
            barH + dpToPx(8)
        } else {
            0
        }
        val bottomMargin = if (controlsVisible) dpToPx(112) else 0
        val sideMargin = if (controlsVisible) dpToPx(14) else 0

        if (params.topMargin == topMargin &&
            params.bottomMargin == bottomMargin &&
            params.leftMargin == sideMargin &&
            params.rightMargin == sideMargin
        ) {
            return
        }

        TransitionManager.beginDelayedTransition(binding.playerView)
        params.setMargins(sideMargin, topMargin, sideMargin, bottomMargin)
        contentFrame.layoutParams = params
    }

    private fun updateSkipSettingsLabel() {
        binding.skipSettingsBtn.text = "${skipSeconds}s"
    }

    private fun updateQualityButtonLabel() {
        binding.qualityBtn.text = if (currentQuality == "original") "Orig" else currentQuality
    }

    private fun performDoubleTapSkip(forward: Boolean) {
        val exo = player ?: return
        val side = if (forward) 1 else -1
        val now = System.currentTimeMillis()
        if (side == lastSkipSide && now - lastSkipTimeMs <= 800L) {
            accumulatedSkipSeconds += skipSeconds
        } else {
            accumulatedSkipSeconds = skipSeconds
            lastSkipSide = side
        }
        lastSkipTimeMs = now

        val deltaMs = side * skipSeconds * 1000L
        val rawTarget = (exo.currentPosition + deltaMs).coerceAtLeast(0L)
        val duration = exo.duration
        val targetMs = if (duration != C.TIME_UNSET && duration > 0L) {
            rawTarget.coerceAtMost(duration)
        } else {
            rawTarget
        }
        exo.seekTo(targetMs)

        overlayHandler.removeCallbacks(hideOverlayRunnable)
        if (forward) {
            binding.skipLeftOverlay.visibility = View.GONE
            binding.skipRightOverlay.text = "+${accumulatedSkipSeconds}s »"
            binding.skipRightOverlay.visibility = View.VISIBLE
        } else {
            binding.skipRightOverlay.visibility = View.GONE
            binding.skipLeftOverlay.text = "« -${accumulatedSkipSeconds}s"
            binding.skipLeftOverlay.visibility = View.VISIBLE
        }
        overlayHandler.postDelayed(hideOverlayRunnable, 750L)
    }

    private fun showQualityDialog() {
        val qualities = arrayOf("original", "720p", "480p", "360p")
        val labels = arrayOf(
            "Original (Direct Stream)",
            "720p (Data Saver)",
            "480p (Mobile)",
            "360p (Low Data)",
        )
        val currentIdx = qualities.indexOf(currentQuality).coerceAtLeast(0)

        MaterialAlertDialogBuilder(this)
            .setTitle("Playback Quality")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                dialog.dismiss()
                val chosen = qualities[which]
                if (chosen != currentQuality) {
                    applyQuality(chosen)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun applyQuality(quality: String) {
        currentQuality = quality
        prefs.setPlaybackQuality(quality)
        updateQualityButtonLabel()

        val exo = player ?: return
        val resumeMs = exo.currentPosition.coerceAtLeast(0L)
        val shouldPlay = exo.playWhenReady

        exo.setMediaItem(buildActiveMediaItem())
        if (resumeMs > 0L) {
            exo.seekTo(resumeMs)
        }
        exo.prepare()
        exo.playWhenReady = shouldPlay
        Toast.makeText(
            this,
            "Quality: ${if (quality == "original") "Original" else quality}",
            Toast.LENGTH_SHORT,
        ).show()
    }

    private fun showSkipSettingsDialog() {
        val presets = intArrayOf(5, 10, 15, 30, 60)
        val labels = arrayOf("5 seconds", "10 seconds", "15 seconds", "30 seconds", "60 seconds", "Custom...")
        val currentIdx = presets.indexOf(skipSeconds)

        MaterialAlertDialogBuilder(this)
            .setTitle("Double-Tap Skip Duration")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                dialog.dismiss()
                if (which < presets.size) {
                    applySkipSeconds(presets[which])
                } else {
                    showCustomSkipDialog()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showCustomSkipDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(skipSeconds.toString())
            hint = "Seconds (1 - 300)"
        }
        val pad = dpToPx(20)
        input.setPadding(pad, pad / 2, pad, pad / 2)

        MaterialAlertDialogBuilder(this)
            .setTitle("Custom Skip Seconds")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val parsed = input.text?.toString()?.trim()?.toIntOrNull()
                if (parsed == null || parsed !in 1..300) {
                    Toast.makeText(this, "Enter a value between 1 and 300 seconds", Toast.LENGTH_SHORT).show()
                } else {
                    applySkipSeconds(parsed)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun applySkipSeconds(seconds: Int) {
        skipSeconds = seconds.coerceIn(1, 300)
        prefs.setSkipSeconds(skipSeconds)
        updateSkipSettingsLabel()
        Toast.makeText(this, "Double-tap skip set to ${skipSeconds}s", Toast.LENGTH_SHORT).show()
    }

    private fun buildActiveMediaItem(): MediaItem {
        val useHls = isVideo &&
            currentQuality != "original" &&
            baseUrl.isNotBlank() &&
            relPath.isNotBlank()

        val mediaUri = if (useHls) {
            ApiClient.buildHlsPlaylistUrl(baseUrl, relPath, currentQuality, streamToken)
        } else {
            streamUrl
        }

        val mediaBuilder = MediaItem.Builder().setUri(Uri.parse(mediaUri))
        if (useHls) {
            mediaBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
        }

        val subUrl = subtitleUrl
        if (!subUrl.isNullOrBlank()) {
            val subtitleConfig = MediaItem.SubtitleConfiguration.Builder(Uri.parse(subUrl))
                .setMimeType(MimeTypes.TEXT_VTT)
                .setLanguage("en")
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()
            mediaBuilder.setSubtitleConfigurations(listOf(subtitleConfig))
        }
        return mediaBuilder.build()
    }

    private fun initPlayer() {
        if (player != null) return

        val incrementMs = skipSeconds * 1000L
        val dataSourceFactory = OkHttpDataSource.Factory(ApiClient.sharedHttpClient)
        val exoPlayer = ExoPlayer.Builder(this)
            .setSeekBackIncrementMs(incrementMs)
            .setSeekForwardIncrementMs(incrementMs)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .build()

        exoPlayer.addListener(
            object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    Toast.makeText(
                        this@PlayerActivity,
                        "Playback error: ${error.localizedMessage ?: "try External Player"}",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            },
        )

        binding.playerView.player = exoPlayer
        exoPlayer.setMediaItem(buildActiveMediaItem())
        if (savedPositionMs > 0L) {
            exoPlayer.seekTo(savedPositionMs)
        }
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true
        player = exoPlayer
    }

    private fun releasePlayer() {
        player?.let { exo ->
            savedPositionMs = exo.currentPosition
            exo.release()
        }
        binding.playerView.player = null
        player = null
    }

    private fun launchExternalPlayer() {
        player?.pause()
        val extIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse(streamUrl), mimeType)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startActivity(Intent.createChooser(extIntent, "Open in external player"))
        } catch (_: Exception) {
            Toast.makeText(this, "No external player app installed", Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_STREAM_URL = "extra_stream_url"
        const val EXTRA_SUBTITLE_URL = "extra_subtitle_url"
        const val EXTRA_MIME_TYPE = "extra_mime_type"
        const val EXTRA_BASE_URL = "extra_base_url"
        const val EXTRA_REL_PATH = "extra_rel_path"
        const val EXTRA_STREAM_TOKEN = "extra_stream_token"
        const val EXTRA_IS_VIDEO = "extra_is_video"
        private const val KEY_POSITION_MS = "position_ms"
    }
}
