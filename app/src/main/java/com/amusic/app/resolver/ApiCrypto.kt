package com.amusic.app.resolver

import org.json.JSONObject
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 与 yy-lx-hub (Node.js) 及 Amusic (Python) 字节级互通的零依赖认证解密器
 * 规范：PBKDF2-HMAC-SHA256 + SHA256-CTR + Encrypt-then-MAC HMAC-SHA256
 */
object ApiCrypto {
    private const val VERSION = 1
    private const val ALG = "PBKDF2-SHA256-CTR-HMAC"
    private const val EXPECTED_SALT_BYTES = 16
    private const val EXPECTED_NONCE_BYTES = 16
    private const val EXPECTED_MAC_BYTES = 32
    private val AAD_PREFIX = "yy-lx-hub:v1:".toByteArray(Charsets.UTF_8)
    const val BUILTIN_SYNC_KEY = "yy-lx-hub::amusic::auto-sync-v1"

    fun decrypt(envelopeJson: String, secret: String = BUILTIN_SYNC_KEY): String {
        val root = JSONObject(envelopeJson)
        if (root.optInt("v") != VERSION || root.optString("alg") != ALG) {
            throw IllegalArgumentException("不支持的密文格式或版本")
        }

        val iterations = root.getInt("iter")
        if (iterations < 10000 || iterations > 1000000) {
            throw IllegalArgumentException("非法的 PBKDF2 迭代次数: $iterations")
        }

        val decoder = Base64.getDecoder()
        val salt = decoder.decode(root.getString("salt").trim())
        val nonce = decoder.decode(root.getString("nonce").trim())
        val ct = decoder.decode(root.getString("ct").trim())
        val mac = decoder.decode(root.getString("mac").trim())

        if (salt.size != EXPECTED_SALT_BYTES || nonce.size != EXPECTED_NONCE_BYTES || mac.size != EXPECTED_MAC_BYTES) {
            throw IllegalArgumentException("密文字段长度无效")
        }

        // 1. 派生密钥 (64 字节: 前 32 为 encKey，后 32 为 macKey)
        val keySpec = PBEKeySpec(secret.toCharArray(), salt, iterations, 64 * 8)
        val keyFactory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val derived = keyFactory.generateSecret(keySpec).encoded

        val encKey = derived.copyOfRange(0, 32)
        val macKey = derived.copyOfRange(32, 64)

        // 2. 校验 MAC (Encrypt-then-MAC，杜绝填充与篡改攻击)
        val hmac = Mac.getInstance("HmacSHA256")
        hmac.init(SecretKeySpec(macKey, "HmacSHA256"))
        hmac.update(AAD_PREFIX)
        hmac.update(salt)
        hmac.update(nonce)
        hmac.update(ct)
        val computedMac = hmac.doFinal()

        if (!MessageDigest.isEqual(computedMac, mac)) {
            throw SecurityException("密文校验失败：HMAC-SHA256 签名不匹配或密钥错误")
        }

        // 3. SHA256-CTR 解密
        val sha256 = MessageDigest.getInstance("SHA-256")
        val plain = ByteArray(ct.size)
        val counterBytes = ByteArray(4)
        var offset = 0
        var counter = 0

        while (offset < ct.size) {
            counterBytes[0] = (counter ushr 24).toByte()
            counterBytes[1] = (counter ushr 16).toByte()
            counterBytes[2] = (counter ushr 8).toByte()
            counterBytes[3] = counter.toByte()

            sha256.reset()
            sha256.update(encKey)
            sha256.update(nonce)
            sha256.update(counterBytes)
            val block = sha256.digest()

            val take = minOf(32, ct.size - offset)
            for (i in 0 until take) {
                plain[offset + i] = (ct[offset + i].toInt() xor block[i].toInt()).toByte()
            }
            offset += take
            counter++
        }

        return String(plain, Charsets.UTF_8)
    }
}
