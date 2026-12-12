package com.matthewho101.vaultstream

import android.content.Intent
import android.net.Uri
import android.os.Bundle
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
import com.matthewho101.vaultstream.databinding.ActivityPlayerBinding

@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlayerBinding
    private var player: ExoPlayer? = null
    private var savedPositionMs: Long = 0L

    private lateinit var streamUrl: String
    private var subtitleUrl: String? = null
    private lateinit var mimeType: String

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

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
        binding.backBtn.setOnClickListener { finish() }
        binding.externalPlayerBtn.setOnClickListener { launchExternalPlayer() }
    }

    override fun onStart() {
        super.onStart()
        initPlayer()
    }

    override fun onStop() {
        super.onStop()
        releasePlayer()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(KEY_POSITION_MS, player?.currentPosition ?: savedPositionMs)
    }

    private fun initPlayer() {
        if (player != null) return

        val dataSourceFactory = OkHttpDataSource.Factory(ApiClient.sharedHttpClient)
        val exoPlayer = ExoPlayer.Builder(this)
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
