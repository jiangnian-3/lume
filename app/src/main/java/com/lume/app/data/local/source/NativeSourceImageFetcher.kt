package com.lume.app.data.local.source

import android.content.Context
import coil3.ImageLoader
import coil3.Uri
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import com.lume.app.AppContainer
import com.lume.app.ContainerOwner
import com.lume.app.data.source.NativeSourceImageRequest
import com.lume.app.data.source.NativeSourceImageUrls
import com.lume.app.domain.ImageBytes
import com.lume.app.domain.SourceFetchException
import okio.Buffer

/** Loads source-owned page URLs through the source client so JM/Pica can restore image bytes. */
class NativeSourceImageFetcher(
    private val request: NativeSourceImageRequest,
    private val container: AppContainer,
    private val options: Options,
) : Fetcher {
    override suspend fun fetch(): FetchResult {
        val bytes = container.sources.fetchSourceImage(request)
        val extension = ImageBytes.extension(bytes)
            ?: throw SourceFetchException("Source image provider returned non-image data")
        val mimeType = when (extension) {
            "jpg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "avif" -> "image/avif"
            "heic" -> "image/heic"
            "bmp" -> "image/bmp"
            "jxl" -> "image/jxl"
            else -> null
        }
        return SourceFetchResult(
            source = ImageSource(Buffer().apply { write(bytes) }, options.fileSystem),
            mimeType = mimeType,
            dataSource = DataSource.NETWORK,
        )
    }

    class Factory : Fetcher.Factory<Uri> {
        override fun create(data: Uri, options: Options, imageLoader: ImageLoader): Fetcher? {
            val raw = data.toString()
            val request = NativeSourceImageUrls.parseImage(raw)
            if (request == null) {
                return if (raw.startsWith(IMAGE_SCHEME, ignoreCase = true)) {
                    Fetcher { throw SourceFetchException("Invalid native source image address") }
                } else {
                    null
                }
            }

            val context = options.context as? Context
            val owner = context?.applicationContext as? ContainerOwner
            val container = owner?.container
            return if (container != null) {
                NativeSourceImageFetcher(request, container, options)
            } else {
                Fetcher { throw SourceFetchException("Native source image loader is unavailable") }
            }
        }

        private companion object {
            const val IMAGE_SCHEME = "lume-source-image:"
        }
    }
}
