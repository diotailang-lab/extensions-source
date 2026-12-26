package eu.kanade.tachiyomi.extension.zh.manjiemao

import android.util.Base64
import keiyoushi.utils.parseAs
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.RSAPublicKey
import java.security.spec.MGF1ParameterSpec
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

/**
 * 漫界猫网页阅读器的加密层：
 * - X-Reader-Key = base64url(JSON.stringify(临时 RSA-OAEP-2048/SHA-256 公钥 JWK))
 * - /reader/config 响应：base64([0x52 0x32 0x01 0x00][256B RSA-OAEP 密钥][12B GCM IV][AES-GCM 密文])，GCM 明文再经 Wu(1)
 * - 图片：响应字节经 Wu(3) 后为 AES-CBC 密文，密钥由 RSA-OAEP 解 wrappedKey 得到
 */
internal object ReaderCrypto {
    private const val RSA_BLOCK = 256
    private const val GCM_IV = 12
    private const val HEAD = 4

    fun generateKeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(2048, SecureRandom())
        return generator.generateKeyPair()
    }

    fun readerKey(publicKey: PublicKey): String {
        val rsa = publicKey as RSAPublicKey
        val n = Base64.encodeToString(unsigned(rsa.modulus), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val e = Base64.encodeToString(unsigned(rsa.publicExponent), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val jwk = "{\"key_ops\":[\"encrypt\"],\"ext\":true,\"alg\":\"RSA-OAEP-256\",\"kty\":\"RSA\",\"n\":\"$n\",\"e\":\"$e\"}"
        return Base64.encodeToString(jwk.toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    fun parseConfig(bodyText: String, privateKey: PrivateKey): ChapterConfig {
        val raw = try {
            Base64.decode(bodyText.trim(), Base64.DEFAULT)
        } catch (e: IllegalArgumentException) {
            throw IllegalStateException("漫界猫：阅读配置响应无法解码", e)
        }
        check(raw.size > HEAD + RSA_BLOCK + GCM_IV) { "漫界猫：阅读配置响应长度异常" }
        check(raw[0] == 0x52.toByte() && raw[1] == 0x32.toByte()) { "漫界猫：阅读配置格式已变更" }

        val aesKey = rsaDecrypt(privateKey, raw.copyOfRange(HEAD, HEAD + RSA_BLOCK))
        val iv = raw.copyOfRange(HEAD + RSA_BLOCK, HEAD + RSA_BLOCK + GCM_IV)
        val cipherText = raw.copyOfRange(HEAD + RSA_BLOCK + GCM_IV, raw.size)
        val intermediate = aesGcmDecrypt(aesKey, iv, cipherText)
        val json = FlowRuntime.wuConfigToJson(intermediate)
        val config = json.parseAs<ChapterConfig>()
        check(config.count in 1..5000 && config.pages.size == config.count) { "漫界猫：阅读配置内容异常" }
        return config
    }

    fun decryptImage(raw: ByteArray, privateKey: PrivateKey, page: PageKey): ByteArray {
        val cipherBytes = FlowRuntime.wuImage(raw)
        val key = rsaDecrypt(privateKey, Base64.decode(page.wrappedKey, Base64.DEFAULT))
        val iv = Base64.decode(page.iv, Base64.DEFAULT)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(cipherBytes)
    }

    private fun rsaDecrypt(privateKey: PrivateKey, data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("RSA/ECB/OAEPPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            privateKey,
            OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT),
        )
        return cipher.doFinal(data)
    }

    private fun aesGcmDecrypt(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        return cipher.doFinal(data)
    }

    private fun unsigned(value: BigInteger): ByteArray {
        val bytes = value.toByteArray()
        return if (bytes.size > 1 && bytes[0] == 0.toByte()) bytes.copyOfRange(1, bytes.size) else bytes
    }
}
