package eu.kanade.tachiyomi.extension.zh.manjiemao

import kotlinx.serialization.Serializable

@Serializable
internal data class PageKey(
    val index: Int,
    val iv: String,
    val wrappedKey: String,
)

@Serializable
internal data class ChapterConfig(
    val count: Int,
    val imageUrl: String,
    val pageId: Long,
    val pages: List<PageKey>,
)
