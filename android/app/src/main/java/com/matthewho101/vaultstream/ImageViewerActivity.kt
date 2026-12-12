package com.matthewho101.vaultstream

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.matthewho101.vaultstream.databinding.ActivityImageViewerBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ImageViewerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityImageViewerBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityImageViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "Image" }
        val imageUrl = intent.getStringExtra(EXTRA_IMAGE_URL).orEmpty()
        val mimeType = intent.getStringExtra(EXTRA_MIME_TYPE).orEmpty().ifBlank { "image/*" }

        if (imageUrl.isBlank()) {
            finish()
            return
        }

        binding.titleText.text = title
        binding.backBtn.setOnClickListener { finish() }
        binding.openExternalBtn.setOnClickListener {
            val extIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(imageUrl), mimeType)
            }
            try {
                startActivity(Intent.createChooser(extIntent, "Open image with"))
            } catch (_: Exception) {
                Toast.makeText(this, "No external viewer installed", Toast.LENGTH_SHORT).show()
            }
        }

        lifecycleScope.launch {
            try {
                val bytes = ApiClient.fetchBytes(imageUrl)
                val bitmap = withContext(Dispatchers.Default) {
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                }
                if (bitmap != null) {
                    binding.imageView.setImageBitmap(bitmap)
                } else {
                    Toast.makeText(this@ImageViewerActivity, "Failed to decode image", Toast.LENGTH_SHORT).show()
                }
            } catch (exc: Exception) {
                Toast.makeText(
                    this@ImageViewerActivity,
                    exc.message ?: "Failed to load image",
                    Toast.LENGTH_SHORT,
                ).show()
            } finally {
                binding.loadingSpinner.visibility = View.GONE
            }
        }
    }

    companion object {
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_IMAGE_URL = "extra_image_url"
        const val EXTRA_MIME_TYPE = "extra_mime_type"
    }
}
