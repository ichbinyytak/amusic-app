package com.amusic.app.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import coil.ImageLoader
import coil.request.ImageRequest
import coil.size.Scale
import com.amusic.app.resolver.HttpClients
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * 歌曲封面异步拉取与防爆缩放
 * 1. 复用共享连接池与单例 ImageLoader
 * 2. 强制缩放到 256x256 RGB_565 (~128KB)，彻底杜绝 Android Binder 1MB TransactionTooLargeException
 */
class ArtworkLoader(context: Context) {

    private val appContext = context.applicationContext

    private val imageLoader: ImageLoader by lazy {
        val client = HttpClients.apiClient.newBuilder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
        ImageLoader.Builder(appContext)
            .okHttpClient(client)
            .build()
    }

    suspend fun loadArtwork(url: String): Bitmap? {
        if (url.isBlank() || url.startsWith("data:")) return null

        return withContext(Dispatchers.IO) {
            try {
                val request = ImageRequest.Builder(appContext)
                    .data(url)
                    .allowHardware(false)
                    .bitmapConfig(Bitmap.Config.RGB_565)
                    .size(256, 256)
                    .scale(Scale.FIT)
                    .build()

                val result = imageLoader.execute(request).drawable
                if (result is BitmapDrawable) {
                    result.bitmap
                } else {
                    null
                }
            } catch (_: Exception) {
                null
            }
        }
    }
}
