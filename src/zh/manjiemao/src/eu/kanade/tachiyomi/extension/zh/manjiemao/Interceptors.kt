package eu.kanade.tachiyomi.extension.zh.manjiemao

import android.util.Base64
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException

/** 给 /reader/config 请求补上固定的 X-Reader-Key。 */
internal class ConfigHeaderInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.url.encodedPath == "/reader/config") {
            val header = ReaderKeys.readerKeyHeader()
            return chain.proceed(request.newBuilder().header("X-Reader-Key", header).build())
        }
        return chain.proceed(request)
    }
}

/**
 * 解密 image.manjiemao.com 返回的正文图片：Wu(3) -> RSA-OAEP 解 wrappedKey -> AES-CBC。
 *
 * Page 的图片 URL 形如 `...0001.app.webp#mjm=<iv>.<wrappedKey>`（均 URL-safe Base64），
 * fragment 不会发送到服务器；解密所需材料全在 URL 里 + 持久化的 RSA 私钥，跨进程有效。
 */
internal class ImageDecryptInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val fragment = request.url.fragment ?: return chain.proceed(request)
        if (!fragment.startsWith(FRAGMENT_PREFIX)) return chain.proceed(request)

        val payload = fragment.removePrefix(FRAGMENT_PREFIX)
        val dot = payload.indexOf('.')
        if (dot <= 0 || dot >= payload.length - 1) {
            throw IOException("漫界猫：图片链接已过期，请在章节页重新打开该章节")
        }
        val iv = decode(payload.substring(0, dot))
        val wrappedKey = decode(payload.substring(dot + 1))
        if (iv.size != AES_IV_SIZE || wrappedKey.size != RSA_BLOCK_SIZE) {
            // 旧版页表（v1.6.1 及以前，fragment 为 #mjm=<会话token>.<页码>）无法在新版还原，
            // 必须让 App 重新调用 getPageList 生成新页表。
            throw IOException("漫界猫：该章节的页面缓存来自旧版本，请点阅读器右上角 ⋮ 菜单里的「刷新」（重新加载章节）；若没有该选项，把作品从书架移除后重新添加")
        }

        val response = chain.proceed(request)
        if (!response.isSuccessful) return response

        val raw = response.body.bytes()
        val headers = response.headers.newBuilder()
            .removeAll("Content-Encoding")
            .removeAll("Content-Length")
            .removeAll("Content-Type")
            .build()
        val code = response.code
        val message = response.message
        val protocol = response.protocol
        response.close()

        val plain = try {
            ReaderCrypto.decryptImage(raw, ReaderKeys.privateKey(), iv, wrappedKey)
        } catch (e: Exception) {
            throw IOException("漫界猫：图片解密失败，请在章节页重新打开该章节（${e.message}）", e)
        }
        return Response.Builder()
            .request(request)
            .protocol(protocol)
            .code(code)
            .message(message)
            .headers(headers)
            .body(plain.toResponseBody("image/jpeg".toMediaType()))
            .build()
    }

    companion object {
        const val FRAGMENT_PREFIX = "mjm="
        private const val AES_IV_SIZE = 16
        private const val RSA_BLOCK_SIZE = 256

        fun encode(value: ByteArray): String =
            Base64.encodeToString(value, Base64.URL_SAFE or Base64.NO_WRAP)

        private fun decode(text: String): ByteArray =
            Base64.decode(text, Base64.URL_SAFE or Base64.NO_WRAP)
    }
}
