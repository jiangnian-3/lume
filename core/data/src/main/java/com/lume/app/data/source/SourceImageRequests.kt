package com.lume.app.data.source

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/** A source-owned image lookup. The URL carries public identifiers only, never credentials. */
sealed interface NativeSourceImageRequest {
    val sourceId: String

    data class ChapterPage(
        override val sourceId: String,
        val titleId: String,
        val chapterId: String,
        val index: Int,
    ) : NativeSourceImageRequest

    data class RemoteImage(
        override val sourceId: String,
        val imageUrl: String,
    ) : NativeSourceImageRequest

    val cacheKey: String
        get() = when (this) {
            is ChapterPage -> "page:$sourceId:$titleId:$chapterId:$index"
            is RemoteImage -> "remote:$sourceId:${imageUrl.hashCode()}"
        }
}

/** Native adapters use this boundary when their upstream client must fetch/decode image bytes. */
interface SourceImageBytes {
    suspend fun fetchImageBytes(request: NativeSourceImageRequest): ByteArray
}

/** Internal chapter identity carried in [com.lume.app.domain.Chapter.url]. */
data class NativeSourceChapterRef(
    val engine: String,
    val titleId: String,
    val chapterId: String,
)

/** Schemes used by native-source chapters and Coil/DownloadStore image handoff. */
object NativeSourceImageUrls {
    private const val IMAGE_SCHEME = "lume-source-image"
    private const val CHAPTER_SCHEME = "lume-source-chapter"

    fun chapter(engine: String, titleId: String, chapterId: String): String =
        "$CHAPTER_SCHEME://${segment(engine)}/${segment(titleId)}/${segment(chapterId)}"

    fun parseChapter(value: String): NativeSourceChapterRef? = try {
        val uri = URI(value)
        val segments = uri.rawPath.orEmpty().split('/').drop(1)
        if (uri.scheme != CHAPTER_SCHEME || uri.rawQuery != null || uri.rawFragment != null || segments.size != 2) {
            null
        } else {
            NativeSourceChapterRef(
                engine = decode(uri.rawAuthority.orEmpty()),
                titleId = decode(segments[0]),
                chapterId = decode(segments[1]),
            ).takeIf { it.engine.isNotBlank() && it.titleId.isNotBlank() && it.chapterId.isNotBlank() }
        }
    } catch (_: Exception) {
        null
    }

    fun page(sourceId: String, titleId: String, chapterId: String, index: Int): String {
        require(index >= 0)
        return "$IMAGE_SCHEME://page/${segment(sourceId)}/${segment(titleId)}/${segment(chapterId)}/$index"
    }

    fun remote(sourceId: String, imageUrl: String): String {
        require(imageUrl.startsWith("https://", ignoreCase = true) || imageUrl.startsWith("http://", ignoreCase = true))
        return "$IMAGE_SCHEME://remote/${segment(sourceId)}/${segment(imageUrl)}"
    }

    fun parseImage(value: String): NativeSourceImageRequest? {
        return try {
            val uri = URI(value)
            if (uri.scheme != IMAGE_SCHEME || uri.rawQuery != null || uri.rawFragment != null) {
                null
            } else {
                val segments = uri.rawPath.orEmpty().split('/').drop(1)
                when (uri.rawAuthority) {
                    "page" -> if (segments.size != 4) null else {
                        NativeSourceImageRequest.ChapterPage(
                            sourceId = decode(segments[0]),
                            titleId = decode(segments[1]),
                            chapterId = decode(segments[2]),
                            index = segments[3].toIntOrNull()?.takeIf { it >= 0 } ?: return null,
                        ).takeIf { it.sourceId.isNotBlank() && it.titleId.isNotBlank() && it.chapterId.isNotBlank() }
                    }
                    "remote" -> if (segments.size != 2) null else {
                        NativeSourceImageRequest.RemoteImage(
                            sourceId = decode(segments[0]),
                            imageUrl = decode(segments[1]),
                        ).takeIf {
                            it.sourceId.isNotBlank() &&
                                (it.imageUrl.startsWith("https://", ignoreCase = true) || it.imageUrl.startsWith("http://", ignoreCase = true))
                        }
                    }
                    else -> null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun segment(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")
    private fun decode(value: String): String = URLDecoder.decode(value, Charsets.UTF_8.name())
}
