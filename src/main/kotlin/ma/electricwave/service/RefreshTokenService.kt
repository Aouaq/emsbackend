package ma.electricwave.service

import ma.electricwave.security.JwtProperties
import ma.electricwave.util.sha256Hex
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.stereotype.Service
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

sealed interface RefreshRotation {
    /** [refreshToken] replaces the presented token. Retrying the same rotation yields the same value. */
    data class Active(val userId: Long, val familyId: String, val refreshToken: String) : RefreshRotation
    data class Reused(val userId: Long, val familyId: String) : RefreshRotation
    data object Invalid : RefreshRotation
}

data class RevokedToken(val userId: Long, val familyId: String)

/** A replay of the last-rotated token is a lost answer being retried until its successor is used; after that it is reuse. */
@Service
class RefreshTokenService(
    private val redisTemplate: StringRedisTemplate,
    private val jwtProperties: JwtProperties
) {

    private val random = SecureRandom()

    fun issue(userId: Long): String {
        val family = UUID.randomUUID().toString()
        val token = newToken()
        val hash = sha256Hex(token)
        val ttl = jwtProperties.refreshExpiration

        redisTemplate.opsForValue().set(tokenKey(hash), "$userId|$family", ttl)
        redisTemplate.opsForValue().set(familyKey(family), hash, ttl)
        redisTemplate.opsForSet().add(userKey(userId), family)
        redisTemplate.expire(userKey(userId), ttl)
        return token
    }

    fun rotate(token: String): RefreshRotation {
        val hash = sha256Hex(token)
        val successor = newToken()
        val result = redisTemplate.execute(
            ROTATE,
            listOf(tokenKey(hash), previousKey(hash)),
            sha256Hex(successor),
            seal(successor, token),
            jwtProperties.refreshExpiration.toMillis().toString(),
            minOf(jwtProperties.refreshReplayWindow, jwtProperties.refreshExpiration).toMillis().toString()
        ).orEmpty()

        val (userId, familyId) = (result.getOrNull(1) as? String)?.let(::parse)
            ?: return RefreshRotation.Invalid
        return when (result.firstOrNull()) {
            "rotated" -> RefreshRotation.Active(userId, familyId, successor)
            "replayed" -> (result.getOrNull(2) as? String)
                ?.let { open(it, token) }
                ?.let { RefreshRotation.Active(userId, familyId, it) }
                ?: RefreshRotation.Invalid
            "reused" -> RefreshRotation.Reused(userId, familyId)
            else -> RefreshRotation.Invalid
        }
    }

    fun revoke(token: String): RevokedToken? {
        val hash = sha256Hex(token)
        // A token whose rotation never reached the client still names its session.
        val owner = redisTemplate.opsForValue().getAndDelete(tokenKey(hash))
            ?: redisTemplate.opsForValue().get(previousKey(hash))
            ?: return null
        val (userId, familyId) = parse(owner) ?: return null
        revokeFamily(familyId, userId)
        return RevokedToken(userId, familyId)
    }

    fun revokeAllForUser(userId: Long) {
        val families = redisTemplate.opsForSet().members(userKey(userId)).orEmpty()
        families.forEach { revokeFamily(it, userId) }
        redisTemplate.delete(userKey(userId))
    }

    fun revokeFamily(familyId: String, userId: Long) {
        val currentHash = redisTemplate.opsForValue().get(familyKey(familyId))
        if (currentHash != null) {
            redisTemplate.delete(tokenKey(currentHash))
        }
        redisTemplate.delete(familyKey(familyId))
        redisTemplate.opsForSet().remove(userKey(userId), familyId)
    }

    private fun newToken(): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteArray(32).also { random.nextBytes(it) })

    /** Only the holder of [presented] can read the successor back out of Redis. */
    private fun seal(successor: String, presented: String): String {
        val nonce = ByteArray(NONCE_BYTES).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, sealingKey(presented), GCMParameterSpec(TAG_BITS, nonce))
        val ciphertext = cipher.doFinal(successor.toByteArray(Charsets.US_ASCII))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(nonce + ciphertext)
    }

    private fun open(sealed: String, presented: String): String? = try {
        val bytes = Base64.getUrlDecoder().decode(sealed)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, sealingKey(presented), GCMParameterSpec(TAG_BITS, bytes, 0, NONCE_BYTES))
        String(cipher.doFinal(bytes, NONCE_BYTES, bytes.size - NONCE_BYTES), Charsets.US_ASCII)
    } catch (ex: Exception) {
        null
    }

    // Domain-separated from the lookup hash, which Redis stores in the clear.
    private fun sealingKey(presented: String) = SecretKeySpec(
        MessageDigest.getInstance("SHA-256").digest("refresh-successor:$presented".toByteArray(Charsets.UTF_8)),
        "AES"
    )

    /** Reads `userId|familyId` from a token record, or from the start of a replay record. */
    private fun parse(value: String): Pair<Long, String>? {
        val separator = value.indexOf('|')
        if (separator <= 0) return null
        val userId = value.substring(0, separator).toLongOrNull() ?: return null
        val familyId = value.substring(separator + 1).substringBefore('|')
        if (familyId.isBlank()) return null
        return userId to familyId
    }

    private fun tokenKey(hash: String): String = "rt:$hash"

    private fun familyKey(familyId: String): String = "rtfam:$familyId"

    private fun previousKey(hash: String): String = "rtprev:$hash"

    private fun userKey(userId: Long): String = "rtuser:$userId"

    private companion object {
        const val NONCE_BYTES = 12
        const val TAG_BITS = 128
        const val TRANSFORMATION = "AES/GCM/NoPadding"

        // Atomic so a concurrent retry never sees a half-rotated family. Derives keys from values: single-node Redis only.
        val ROTATE = DefaultRedisScript(
            """
            local owner = redis.call('GETDEL', KEYS[1])
            if owner then
              local sep = string.find(owner, '|', 1, true)
              if not sep then return {'invalid'} end
              local userId = string.sub(owner, 1, sep - 1)
              local family = string.sub(owner, sep + 1)
              local current = redis.call('GET', 'rtfam:' .. family)
              if not current then return {'invalid'} end
              if 'rt:' .. current ~= KEYS[1] then
                redis.call('DEL', 'rt:' .. current, 'rtfam:' .. family)
                redis.call('SREM', 'rtuser:' .. userId, family)
                return {'reused', owner}
              end
              redis.call('SET', 'rt:' .. ARGV[1], owner, 'PX', ARGV[3])
              redis.call('SET', 'rtfam:' .. family, ARGV[1], 'PX', ARGV[3])
              redis.call('SADD', 'rtuser:' .. userId, family)
              redis.call('PEXPIRE', 'rtuser:' .. userId, ARGV[3])
              redis.call('SET', KEYS[2], owner .. '|' .. ARGV[1] .. '|' .. ARGV[2], 'PX', ARGV[4])
              return {'rotated', owner}
            end

            local record = redis.call('GET', KEYS[2])
            if not record then return {'invalid'} end
            local a = string.find(record, '|', 1, true)
            local b = a and string.find(record, '|', a + 1, true)
            local c = b and string.find(record, '|', b + 1, true)
            if not c then return {'invalid'} end
            local userId = string.sub(record, 1, a - 1)
            local family = string.sub(record, a + 1, b - 1)
            local successor = string.sub(record, b + 1, c - 1)
            local owner = string.sub(record, 1, b - 1)
            local current = redis.call('GET', 'rtfam:' .. family)
            if not current then return {'invalid'} end
            if current == successor then
              if redis.call('EXISTS', 'rt:' .. successor) == 1 then
                return {'replayed', owner, string.sub(record, c + 1)}
              end
              return {'invalid'}
            end
            redis.call('DEL', 'rt:' .. current, 'rtfam:' .. family)
            redis.call('SREM', 'rtuser:' .. userId, family)
            return {'reused', owner}
            """.trimIndent(),
            List::class.java
        )
    }
}
