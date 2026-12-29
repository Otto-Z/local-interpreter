package com.localinterpreter.tablet.data

import java.util.Base64

/** 加密一小段字节，返回「IV + 密文」；解密收同样的格式。Android 上用 [KeystoreCipher]。 */
interface SecretCipher {
    fun encrypt(plain: ByteArray): ByteArray
    fun decrypt(blob: ByteArray): ByteArray
}

/**
 * API Key、同步令牌这类密钥在 SharedPreferences 里加密存放（2026-12 审查：以前是明文）。
 *
 * 存的格式是 `enc1:` + Base64(IV + 密文)。读到没有前缀的值就是旧版明文，照常用，下次保存时加密。
 * 解不开（比如系统密钥库被清掉）[open] 返回 null，调用方当成空值，让用户重新填；加密失败 [seal] 退回明文，
 * 功能不受影响（和以前一样），原因交给 [onError] 写日志。
 *
 * 设置每改一项都会整体保存一次，所以 [seal] 按字段缓存：明文没变就沿用上次的密文，不重复调用密钥库。
 * 设置读写用 [read] / [write]：解不开的密文原样留着（密钥库可能只是一时出错），用户没填新值之前保存设置不会把它
 * 覆盖成空，下次启动再试着解。
 * 纯 JVM 逻辑，单元测试见 SecretBoxTest。
 */
class SecretBox(
    private val cipher: SecretCipher,
    private val onError: (String, Throwable) -> Unit = { _, _ -> },
) {
    private val cache = HashMap<String, Pair<String, String>>()
    /** 解不开的字段 → 存着的密文。 */
    private val unreadable = HashMap<String, String>()

    /** 读设置里存的值：返回明文，解不开返回空字符串（密文记下来，[write] 时原样写回）。 */
    @Synchronized
    fun read(field: String, stored: String): String {
        if (stored.isEmpty()) return ""
        val plain = open(field, stored)
        if (plain == null) {
            unreadable[field] = stored
            return ""
        }
        unreadable.remove(field)
        return plain
    }

    /** 要存进设置的值：一般是 [seal] 的结果；这一项解不开、用户也没填新值时，原样返回那份密文。 */
    @Synchronized
    fun write(field: String, plain: String): String {
        if (plain.isEmpty()) unreadable[field]?.let { return it }
        unreadable.remove(field)
        return seal(field, plain)
    }

    @Synchronized
    fun seal(field: String, plain: String): String {
        if (plain.isEmpty()) return ""
        cache[field]?.let { (p, sealed) -> if (p == plain) return sealed }
        val sealed = try {
            PREFIX + Base64.getEncoder().encodeToString(cipher.encrypt(plain.toByteArray(Charsets.UTF_8)))
        } catch (t: Throwable) {
            onError("加密 $field 失败，这次按明文保存", t)
            return plain
        }
        cache[field] = plain to sealed
        return sealed
    }

    /** [stored] 是 SharedPreferences 里存的值。返回明文；解不开返回 null。 */
    @Synchronized
    fun open(field: String, stored: String): String? {
        if (!isSealed(stored)) return stored
        return try {
            val plain = String(cipher.decrypt(Base64.getDecoder().decode(stored.substring(PREFIX.length))), Charsets.UTF_8)
            cache[field] = plain to stored
            plain
        } catch (t: Throwable) {
            onError("解密 $field 失败，当成没填", t)
            null
        }
    }

    fun isSealed(stored: String): Boolean = stored.startsWith(PREFIX)

    companion object {
        const val PREFIX = "enc1:"
    }
}
