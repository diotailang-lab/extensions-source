package eu.kanade.tachiyomi.extension.zh.manjiemao

import android.util.Base64
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.asJsoup
import kotlinx.serialization.json.JsonElement
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import java.util.Locale
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Manjiemao : KeiSource() {
    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = apply {
        addInterceptor(ConfigHeaderInterceptor())
        addInterceptor(ImageDecryptInterceptor())
    }
        .rateLimit(6, 1.seconds) { it.host.endsWith("manjiemao.com") }

    override fun Headers.Builder.configureHeaders(): Headers.Builder = set("Accept-Language", "zh-CN,zh;q=0.9")

    override fun getFilterList(data: JsonElement?): FilterList = buildFilters()

    override suspend fun getPopularMangaList(page: Int): MangasPage =
        parseListing(client.get(listingUrl(page, "hot", "", "", ""), Fetch.DOCUMENT).asJsoup(), page)

    override suspend fun getLatestMangaList(page: Int): MangasPage =
        parseListing(client.get(listingUrl(page, "update", "", "", ""), Fetch.DOCUMENT).asJsoup(), page)

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        if (query.isNotBlank()) {
            val url = baseUrl.toHttpUrl().newBuilder()
                .addPathSegment("search")
                .addQueryParameter("searchString", query.trim())
                .build()
            // 站内搜索不翻页
            return parseListing(client.get(url, Fetch.DOCUMENT).asJsoup(), 0)
        }
        val selected = filters.filterIsInstance<QueryFilter>()
        val order = selected.getOrNull(0)?.value ?: "hot"
        val typeId = selected.getOrNull(1)?.value.orEmpty()
        val status = selected.getOrNull(2)?.value.orEmpty()
        val country = selected.getOrNull(3)?.value.orEmpty()
        return parseListing(client.get(listingUrl(page, order, typeId, status, country), Fetch.DOCUMENT).asJsoup(), page)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (!url.host.endsWith("manjiemao.com")) return null
        val path = url.encodedPath
        if (!MANGA_PATH.matches(path) && !MANGA_PATH.matches("$path/")) return null
        val slugPath = if (path.endsWith("/")) path else "$path/"
        val doc = client.get(baseUrl + slugPath, Fetch.DOCUMENT).asJsoup()
        return applyDetails(SManga(url = slugPath, title = ""), doc)
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val doc = client.get(baseUrl + manga.url, Fetch.DOCUMENT).asJsoup()
        if (fetchDetails) applyDetails(manga, doc)
        val list = if (fetchChapters) parseChapters(doc) else chapters
        return SMangaUpdate(manga, list)
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val chapterUrl = baseUrl + chapter.url
        val doc = client.get(chapterUrl, Fetch.DOCUMENT).asJsoup()
        val reader = doc.selectFirst("#manga-reader")
            ?: throw IllegalStateException("漫界猫：当前网络只返回了 APP 观看页，请确认手机代理已开启并让 Mihon 走代理出口")

        val mangaId = reader.attr("data-manga-id").trim()
        val pagePath = reader.attr("data-page-path").trim()
            .ifEmpty { CHAPTER_PATH.find(chapter.url)?.groupValues?.get(2).orEmpty() }
        if (mangaId.isEmpty() || pagePath.isEmpty()) throw IllegalStateException("漫界猫：章节链接已变更")

        // 站点新版 reader-ui.<hash>.js 把字节变换改成了 WebAssembly + 改名（Wu→B0/C0 等），宿主 QuickJS 没有 WebAssembly；
        // 而服务端仍保留旧协议：config 请求不带 version 时，旧脚本的 Wu 仍能解开当前配置与图片（已实测）。
        // 因此这里固定加载旧版脚本，并且 config 请求不携带 version 参数。
        val scriptUrl = "$baseUrl/js/$LEGACY_SCRIPT_NAME"
        val scriptSource = client.get(scriptUrl, Fetch.DOCUMENT).use { it.body.string() }
        FlowRuntime.ensureLoaded(scriptUrl, scriptSource)

        // X-Reader-Key 由 ConfigHeaderInterceptor 用持久化密钥自动注入；RSA 密钥对跨进程复用（ReaderKeys）
        val configUrl = "$baseUrl/reader/config?mangaId=$mangaId&pagePath=$pagePath"
        val response = client.get(configUrl, Fetch.XHR, ensureSuccess = false)
        val code = response.code
        val bodyText = response.use { it.body.string() }
        when {
            code == 200 -> Unit
            code == 401 -> throw IllegalStateException("漫界猫：该章节需要登录后再看（401），本插件使用网页端匿名通道")
            code == 403 && bodyText.contains("APP_ONLY") ->
                throw IllegalStateException("漫界猫：该章节只提供 APP 观看（APP_ONLY），或当前出口不在可读区域")
            code == 403 -> throw IllegalStateException("漫界猫：当前网络无法观看该章节（403）")
            else -> throw IllegalStateException("漫界猫：阅读配置请求失败（HTTP $code）")
        }

        val config = ReaderCrypto.parseConfig(bodyText, ReaderKeys.privateKey())
        val pages = config.pages.sortedBy { it.index }

        // 每页把自身的 iv / wrappedKey 放进 URL fragment（不发给服务器）：进程重建后仍可解密
        return pages.mapIndexed { i, page ->
            val imageUrl = config.imageUrl.replace("{index}", String.format(Locale.US, "%04d", i + 1))
            val iv = ImageDecryptInterceptor.encode(Base64.decode(page.iv, Base64.DEFAULT))
            val wrappedKey = ImageDecryptInterceptor.encode(Base64.decode(page.wrappedKey, Base64.DEFAULT))
            Page(i, imageUrl = "$imageUrl#${ImageDecryptInterceptor.FRAGMENT_PREFIX}$iv.$wrappedKey")
        }
    }

    private fun listingUrl(page: Int, orderBy: String, typeId: String, status: String, country: String): String {
        val query = buildList {
            add("orderBy=$orderBy")
            if (typeId.isNotEmpty()) add("typeId=$typeId")
            if (status.isNotEmpty()) add("status=$status")
            if (country.isNotEmpty()) add("mangaCountryType=$country")
            if (page > 1) add("page=$page")
        }.joinToString("&")
        return "$baseUrl/comics?$query"
    }

    private fun parseListing(doc: Document, page: Int): MangasPage {
        val mangas = doc.select("article.card").mapNotNull { card ->
            val link = card.selectFirst("a.card-title[href]") ?: card.selectFirst("a.cover[href]") ?: return@mapNotNull null
            val href = link.attr("href").trim()
            val title = card.selectFirst("a.card-title")?.text()?.trim().orEmpty()
                .ifEmpty { card.selectFirst("img[alt]")?.attr("alt")?.trim().orEmpty() }
            if (href.isEmpty() || title.isEmpty()) return@mapNotNull null

            val thumbnail = card.selectFirst("img")?.let { img ->
                img.absUrl("src").ifEmpty { img.absUrl("data-src") }.ifEmpty { img.absUrl("data-original") }
            }?.takeIf { it.isNotEmpty() }
            SManga(url = href, title = title, thumbnailUrl = thumbnail)
        }
        val nextPage = Regex("""[?&]page=${page + 1}(?:&|$)""")
        val hasNext = page > 0 && doc.select("a[href]").any { nextPage.containsMatchIn(it.attr("href").replace("&amp;", "&")) }
        return MangasPage(mangas, hasNext)
    }

    private fun applyDetails(manga: SManga, doc: Document): SManga {
        doc.selectFirst(".detail-copy h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }?.let { manga.title = it }
        doc.selectFirst(".detail-cover img")?.let { img ->
            (img.absUrl("src").ifEmpty { img.absUrl("data-src") }).takeIf { it.isNotEmpty() }?.let { manga.thumbnailUrl = it }
        }
        doc.selectFirst(".description")?.text()?.let { manga.description = decodeEntities(it).trim() }
        doc.selectFirst(".alias")?.text()?.removePrefix("别名：")?.removePrefix("别名:")?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { manga.altTitles = listOf(it) }

        val tags = doc.select(".detail-tags span").map { it.text().trim() }.filter { it.isNotEmpty() }
        tags.firstOrNull { !it.startsWith("更新") && !it.contains("连载") && !it.contains("完结") }
            ?.let { manga.author = it }
        manga.status = when {
            tags.any { it.contains("已完结") || it == "完结" } -> SManga.Status.COMPLETED
            tags.any { it.contains("连载") } -> SManga.Status.ONGOING
            else -> SManga.Status.UNKNOWN
        }
        manga.initialized = true
        return manga
    }

    private fun parseChapters(doc: Document): List<SChapter> =
        doc.select("#chapters .chapter-grid a[href]").mapNotNull { a ->
            val href = a.attr("href").trim()
            if (!CHAPTER_PATH.matches(href)) return@mapNotNull null
            val name = a.ownText().trim().ifEmpty { a.text().replace("↗", "").trim() }
            if (name.isEmpty()) return@mapNotNull null
            SChapter(
                url = href,
                name = name,
                number = CHAPTER_NUMBER.find(name)?.groupValues?.get(1)?.toDoubleOrNull(),
            )
        }

    private fun decodeEntities(text: String): String = text
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")

    companion object {
        private const val LEGACY_SCRIPT_NAME = "reader-ui.35ce2fc69c38.js"
        private val MANGA_PATH = Regex("""^/mc-[a-z0-9]+/?$""")
        private val CHAPTER_PATH = Regex("""^(/mc-[a-z0-9]+)/(\d+)\.html$""")
        private val CHAPTER_NUMBER = Regex("""^\s*第?(\d+(?:\.\d+)?)""")
    }
}
