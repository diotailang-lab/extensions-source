package eu.kanade.tachiyomi.extension.zh.manjiemao

import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.security.PrivateKey
import java.util.concurrent.ConcurrentHashMap

/** 一次性配置请求头：token -> X-Reader-Key。 */
internal object KeyVault {
    private val headers = ConcurrentHashMap<String, String>()

    fun put(token: String, header: String) {
        if (headers.size > 64) headers.clear()
        headers[token] = header
    }

    fun get(token: String): String? = headers[token]
}

internal class ImageSession(
    val privateKey: PrivateKey,
    val pages: List<PageKey>,
)

/** 章节配置会话：token -> (RSA 私钥, 每页 wrappedKey/iv)。 */
internal object ImageVault {
    private val sessions = ConcurrentHashMap<String, ImageSession>()

    fun put(token: String, session: ImageSession) {
        if (sessions.size > 64) sessions.clear()
        sessions[token] = session
    }

    fun get(token: String): ImageSession? = sessions[token]
}

/** 给 /reader/config 请求补上 X-Reader-Key。 */
internal class ConfigHeaderInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.url.encodedPath == "/reader/config") {
            val token = request.url.queryParameter(PARAM_TOKEN)
            val header = token?.let { KeyVault.get(it) }
            if (header != null) {
                return chain.proceed(request.newBuilder().header("X-Reader-Key", header).build())
            }
        }
        return chain.proceed(request)
    }

    companion object {
        const val PARAM_TOKEN = "_mjm"
    }
}

/** 解密 image.manjiemao.com 返回的正文图片：Wu(3) -> AES-CBC。 */
internal class ImageDecryptInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val fragment = request.url.fragment ?: return chain.proceed(request)
        if (!fragment.startsWith(FRAGMENT_PREFIX)) return chain.proceed(request)

        val payload = fragment.removePrefix(FRAGMENT_PREFIX)
        val token = payload.substringBefore('.', "")
        val index = payload.substringAfter('.', "").toIntOrNull()
        val session = token.takeIf { it.isNotEmpty() }?.let { ImageVault.get(it) }
        val page = index?.let { session?.pages?.getOrNull(it) }
        if (session == null || page == null) {
            throw IOException("漫界猫：阅读会话已过期，请重新打开章节后再试")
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

        val plain = ReaderCrypto.decryptImage(raw, session.privateKey, page)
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
    }
}
