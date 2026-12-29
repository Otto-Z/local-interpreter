package com.localinterpreter.tablet.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class SecretBoxTest {
    /** 和 KeystoreCipher 一样的 AES-GCM 格式，只是密钥在内存里。 */
    private class MemoryCipher(var key: SecretKey = newKey()) : SecretCipher {
        var encryptCalls = 0
        var fail = false

        override fun encrypt(plain: ByteArray): ByteArray {
            if (fail) throw IllegalStateException("keystore down")
            encryptCalls++
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            return iv + c.doFinal(plain)
        }

        override fun decrypt(blob: ByteArray): ByteArray {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob, 0, 12))
            return c.doFinal(blob, 12, blob.size - 12)
        }

        companion object {
            fun newKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        }
    }

    @Test
    fun roundTrip() {
        val cipher = MemoryCipher()
        val sealed = SecretBox(cipher).seal("apiKey", "sk-测试-123")
        assertTrue(sealed.startsWith(SecretBox.PREFIX))
        assertFalse(sealed.contains("sk-"))
        // 新的 SecretBox 没有缓存，必须真的解密。
        assertEquals("sk-测试-123", SecretBox(cipher).open("apiKey", sealed))
    }

    @Test
    fun emptyStaysEmpty() {
        val cipher = MemoryCipher()
        val box = SecretBox(cipher)
        assertEquals("", box.seal("apiKey", ""))
        assertEquals(0, cipher.encryptCalls)
    }

    @Test
    fun legacyPlaintextIsReadAsIs() {
        val box = SecretBox(MemoryCipher())
        assertFalse(box.isSealed("plain-token"))
        assertEquals("plain-token", box.open("cloudSyncToken", "plain-token"))
    }

    @Test
    fun unchangedValueIsNotReEncrypted() {
        val cipher = MemoryCipher()
        val box = SecretBox(cipher)
        val a = box.seal("apiKey", "k1")
        val b = box.seal("apiKey", "k1")
        assertEquals(a, b)
        assertEquals(1, cipher.encryptCalls)
        assertNotEquals(a, box.seal("apiKey", "k2"))
        assertEquals(2, cipher.encryptCalls)
        // 读出来的密文也进缓存，保存同一个值不用再加密。
        val fresh = SecretBox(cipher)
        assertEquals("k2", fresh.open("apiKey", box.seal("apiKey", "k2")))
        fresh.seal("apiKey", "k2")
        assertEquals(2, cipher.encryptCalls)
    }

    @Test
    fun lostKeyMeansEmptyNotCrash() {
        val cipher = MemoryCipher()
        val sealed = SecretBox(cipher).seal("apiKey", "secret")
        cipher.key = MemoryCipher.newKey()
        var errors = 0
        assertNull(SecretBox(cipher) { _, _ -> errors++ }.open("apiKey", sealed))
        assertEquals(1, errors)
        assertNull(SecretBox(cipher).open("apiKey", SecretBox.PREFIX + "not base64!"))
    }

    @Test
    fun unreadableValueIsKeptUntilUserEntersANewOne() {
        val cipher = MemoryCipher()
        val sealed = SecretBox(cipher).seal("cloudSyncToken", "token-1")
        val goodKey = cipher.key
        cipher.key = MemoryCipher.newKey() // 密钥库一时解不开
        val box = SecretBox(cipher)
        assertEquals("", box.read("cloudSyncToken", sealed))
        // 用户改了别的设置，整体保存：解不开的密文原样写回，不能被覆盖成空。
        assertEquals(sealed, box.write("cloudSyncToken", ""))
        // 下次启动密钥库好了，还能读出来。
        cipher.key = goodKey
        assertEquals("token-1", SecretBox(cipher).read("cloudSyncToken", sealed))
        // 用户填了新值：换成新值的密文。
        val replaced = box.write("cloudSyncToken", "token-2")
        assertNotEquals(sealed, replaced)
        cipher.key = goodKey
        assertEquals("token-2", SecretBox(cipher).read("cloudSyncToken", replaced))
    }

    @Test
    fun readAndWriteKeepPlainEmptyAndMigrateLegacy() {
        val box = SecretBox(MemoryCipher())
        assertEquals("", box.read("apiKey", ""))
        assertEquals("", box.write("apiKey", ""))
        assertEquals("legacy", box.read("apiKey", "legacy"))
        assertTrue(box.write("apiKey", "legacy").startsWith(SecretBox.PREFIX))
    }

    @Test
    fun encryptFailureFallsBackToPlaintext() {
        val cipher = MemoryCipher().apply { fail = true }
        var errors = 0
        val box = SecretBox(cipher) { _, _ -> errors++ }
        assertEquals("secret", box.seal("apiKey", "secret"))
        assertEquals(1, errors)
        assertEquals("secret", box.open("apiKey", "secret"))
    }
}
