package com.matthewho101.vaultstream

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.view.View
import android.widget.ImageView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

object ThumbnailLoader {
    private const val MAX_CACHE_BYTES = 16 * 1024 * 1024 // 16 MB RAM-only cache

    private val semaphore = Semaphore(3)

    private val cache = object : LruCache<String, Bitmap>(MAX_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun clear() {
        cache.evictAll()
    }

    fun load(
        url: String,
        imageView: ImageView,
        fallbackView: View,
        scope: CoroutineScope,
    ) {
        imageView.tag = url
        val cached = cache.get(url)
        if (cached != null && !cached.isRecycled) {
            imageView.setImageBitmap(cached)
            imageView.visibility = View.VISIBLE
            fallbackView.visibility = View.GONE
            return
        }

        imageView.setImageDrawable(null)
        imageView.visibility = View.GONE
        fallbackView.visibility = View.VISIBLE

        scope.launch {
            val bitmap = try {
                semaphore.withPermit {
                    val again = cache.get(url)
                    if (again != null && !again.isRecycled) {
                        again
                    } else {
                        val bytes = ApiClient.fetchBytes(url)
                        withContext(Dispatchers.Default) {
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        }?.also { decoded ->
                            cache.put(url, decoded)
                        }
                    }
                }
            } catch (_: Exception) {
                null
            }

            if (imageView.tag == url && bitmap != null && !bitmap.isRecycled) {
                imageView.setImageBitmap(bitmap)
                imageView.visibility = View.VISIBLE
                fallbackView.visibility = View.GONE
            }
        }
    }
}
