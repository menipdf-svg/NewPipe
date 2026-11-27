package org.schabi.newpipe.contentfilter

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import coil3.asImage
import coil3.decode.DataSource
import coil3.intercept.Interceptor
import coil3.request.ImageRequest
import coil3.request.ImageResult
import coil3.request.SuccessResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Sits in the image loader, so every picture of the app (list thumbnails, channel pictures,
 * comments, banners...) is checked before it is shown. A picture with a woman, or one that could
 * not be checked, is replaced by a black one.
 */
class ContentFilterImageInterceptor(private val context: Context) : Interceptor {
    private val black by lazy {
        Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            .apply { eraseColor(Color.BLACK) }
            .asImage()
    }

    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val url = chain.request.data as? String
        if (url == null || !url.startsWith("http") || !ImageFilter.isActive(context)) {
            return chain.proceed()
        }

        when (ImageFilter.cached(context, url)) {
            false -> return hidden(chain.request)
            true -> return chain.proceed()
            null -> Unit
        }

        val result = chain.proceed()
        if (result !is SuccessResult) {
            return result
        }
        val jpeg = withContext(Dispatchers.Default) { ImageFilter.toJpeg(result.image) }
            ?: return hidden(chain.request)
        return if (ImageFilter.check(context, url, jpeg) == true) {
            result
        } else {
            hidden(chain.request)
        }
    }

    private fun hidden(request: ImageRequest): ImageResult = SuccessResult(
        image = black,
        request = request,
        dataSource = DataSource.MEMORY
    )
}
