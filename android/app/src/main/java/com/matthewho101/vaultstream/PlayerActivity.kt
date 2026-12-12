package com.matthewho101.vaultstream

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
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

    private var skipSeconds: Int = 10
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

        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "Video" }
        streamUrl = intent.getStringExtra(EXTRA_STREAM_URL).orEmpty()
        subtitleUrl = intent.getStringExtra(EXTRA_SUBTITLE_URL)
        mimeType = intent.getStringExtra(EXTRA_MIME_TYPE).orEmpty().ifBlank { "video/*" }

        if (streamUrl.isBlank()) {
            finish()
            return
        }

        if (savedInstanceState != null) {
            savedPositionMs = savedInstanceState.getLong(KEY_POSITION_MS, 0L)
        }

        binding.titleText.text = title
        updateSkipSettingsLabel()
        binding.backBtn.setOnClickListener { finish() }
        binding.skipSettingsBtn.setOnClickListener { showSkipSettingsDialog() }
        binding.externalPlayerBtn.setOnClickListener { launchExternalPlayer() }

        binding.playerView.setControllerVisibilityListener(
            PlayerView.ControllerVisibilityListener { visibility ->
                binding.playerTopBar.visibility = visibility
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

    private fun updateSkipSettingsLabel() {
        binding.skipSettingsBtn.text = "Skip: ${skipSeconds}s"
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
        val pad = (20 * resources.displayMetrics.density).toInt()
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

    private fun initPlayer() {
        if (player != null) return

        val incrementMs = skipSeconds * 1000L
        val dataSourceFactory = OkHttpDataSource.Factory(ApiClient.sharedHttpClient)
        val exoPlayer = ExoPlayer.Builder(this)
            .setSeekBackIncrementMs(incrementMs)
            .setSeekForwardIncrementMs(incrementMs)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .build()

        val mediaBuilder = MediaItem.Builder().setUri(Uri.parse(streamUrl))
        val subUrl = subtitleUrl
        if (!subUrl.isNullOrBlank()) {
            val subtitleConfig = MediaItem.SubtitleConfiguration.Builder(Uri.parse(subUrl))
                .setMimeType(MimeTypes.TEXT_VTT)
                .setLanguage("en")
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()
            mediaBuilder.setSubtitleConfigurations(listOf(subtitleConfig))
        }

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
        exoPlayer.setMediaItem(mediaBuilder.build())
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
        private const val KEY_POSITION_MS = "position_ms"
    }
}
