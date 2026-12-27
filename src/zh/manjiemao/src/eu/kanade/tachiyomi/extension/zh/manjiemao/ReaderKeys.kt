package eu.kanade.tachiyomi.extension.zh.manjiemao

import android.content.Context
import android.util.Base64
import keiyoushi.utils.applicationContext
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.PublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

/**
 * 持久化的阅读密钥：RSA 密钥对只在首次使用时生成一次并保存到 SharedPreferences。
 *
 * 这样每页图片 URL 只需在自己的 fragment 里携带本页的 iv 与 wrappedKey；
 * 即使 App 进程被回收重建，或 Mihon 用数据库里缓存的旧 Page 列表继续翻页 / 续传下载，也能解密，
 * 不再依赖内存里的会话对象。
 */
internal object ReaderKeys {
    private const val PREFS = "manjiemao_reader_keys"
    private const val KEY_PRIVATE = "rsa_private_pkcs8"
    private const val KEY_PUBLIC = "rsa_public_x509"
    private const val KEY_HEADER = "reader_key_header"
    private val lock = Any()

    @Volatile private var privateKeyCache: PrivateKey? = null
    @Volatile private var headerCache: String? = null

    private fun prefs() = applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun privateKey(): PrivateKey {
        privateKeyCache?.let { return it }
        synchronized(lock) {
            privateKeyCache?.let { return it }
            val p = prefs()
            val savedPrivate = p.getString(KEY_PRIVATE, null)
            if (savedPrivate != null) {
                val private = runCatching {
                    KeyFactory.getInstance("RSA").generatePrivate(
                        PKCS8EncodedKeySpec(Base64.decode(savedPrivate, Base64.NO_WRAP)),
                    )
                }.getOrNull()
                if (private != null) {
                    privateKeyCache = private
                    return private
                }
            }
            val pair = ReaderCrypto.generateKeyPair()
            p.edit()
                .putString(KEY_PRIVATE, Base64.encodeToString(pair.private.encoded, Base64.NO_WRAP))
                .putString(KEY_PUBLIC, Base64.encodeToString(pair.public.encoded, Base64.NO_WRAP))
                .remove(KEY_HEADER)
                .apply()
            headerCache = null
            privateKeyCache = pair.private
            return pair.private
        }
    }

    /** X-Reader-Key：由持久化公钥导出的 JWK，base64url(JSON)。 */
    fun readerKeyHeader(): String {
        headerCache?.let { return it }
        synchronized(lock) {
            headerCache?.let { return it }
            privateKey()
            val p = prefs()
            val cached = p.getString(KEY_HEADER, null)
            if (cached != null) {
                headerCache = cached
                return cached
            }
            val public = runCatching {
                KeyFactory.getInstance("RSA").generatePublic(
                    X509EncodedKeySpec(Base64.decode(p.getString(KEY_PUBLIC, "") ?: "", Base64.NO_WRAP)),
                )
            }.getOrNull() ?: throw IllegalStateException("漫界猫：阅读密钥读取失败")

            val header = ReaderCrypto.readerKey(public)
            p.edit().putString(KEY_HEADER, header).apply()
            headerCache = header
            return header
        }
    }
}
