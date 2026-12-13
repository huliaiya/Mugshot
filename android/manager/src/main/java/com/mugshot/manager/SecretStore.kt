package com.mugshot.manager

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 敏感配置（服务端 sudo 密码）加密存储。
 *
 * 密钥由 Android Keystore 生成并保管（不可导出），落盘的只有 AES-GCM 密文，
 * 备份/换机后解不开就是空值，不会把明文密码带出去。
 */
object SecretStore {
    private const val KEY_ALIAS = "mugshot_manager_secret"
    private const val PROVIDER = "AndroidKeyStore"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return gen.generateKey()
    }

    fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        return try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key())
            val iv = Base64.encodeToString(c.iv, Base64.NO_WRAP)
            val data = Base64.encodeToString(c.doFinal(plain.toByteArray()), Base64.NO_WRAP)
            "$iv:$data"
        } catch (_: Throwable) {
            ""
        }
    }

    fun decrypt(blob: String): String {
        if (blob.isBlank()) return ""
        return try {
            val parts = blob.split(":", limit = 2)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(
                Cipher.DECRYPT_MODE,
                key(),
                GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)),
            )
            String(c.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)))
        } catch (_: Throwable) {
            ""
        }
    }
}
