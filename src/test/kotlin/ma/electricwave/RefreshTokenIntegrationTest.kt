package ma.electricwave

import com.jayway.jsonpath.JsonPath
import ma.electricwave.security.JwtProperties
import ma.electricwave.util.sha256Hex
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@MobileApiIntegrationTest
class RefreshTokenIntegrationTest : ApiTestSupport() {

    @Autowired
    private lateinit var redis: StringRedisTemplate

    @Autowired
    private lateinit var jwtProperties: JwtProperties

    @Test
    fun `login returns access and refresh tokens`() {
        val email = uniqueEmail()
        registerAndVerify(email)

        mockMvc.perform(
            post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"email":"$email","password":"$DEFAULT_PASSWORD"}""")
        ).andExpect(status().isOk)
            .andExpect(jsonPath("$.token").isNotEmpty)
            .andExpect(jsonPath("$.refreshToken").isNotEmpty)
            .andExpect(jsonPath("$.expiresIn").value(900))
    }

    @Test
    fun `refresh rotates the token`() {
        val email = uniqueEmail()
        registerAndVerify(email)
        val first = login(email)

        val refreshed = refresh(first.refreshToken)
        assertTrue(refreshed.accessToken.isNotBlank())
        assertNotEquals(first.refreshToken, refreshed.refreshToken)
    }

    @Test
    fun `retrying a refresh whose answer was lost returns the same successor`() {
        val email = uniqueEmail()
        registerAndVerify(email)
        val first = login(email)

        val lost = refresh(first.refreshToken)
        val retried = refresh(first.refreshToken)

        assertEquals(lost.refreshToken, retried.refreshToken)
        assertNotEquals(first.refreshToken, retried.refreshToken)
        // The session goes on from the successor as if the first answer had arrived.
        val next = refresh(retried.refreshToken)
        assertNotEquals(retried.refreshToken, next.refreshToken)
    }

    @Test
    fun `replaying a token after its successor was used revokes the session`() {
        val email = uniqueEmail()
        registerAndVerify(email)
        val first = login(email)
        val second = refresh(first.refreshToken)
        val third = refresh(second.refreshToken)

        mockMvc.perform(refreshRequest(first.refreshToken))
            .andExpect(status().isUnauthorized)
            .andExpect(jsonPath("$.code").value("REFRESH_TOKEN_REUSED"))

        mockMvc.perform(refreshRequest(third.refreshToken))
            .andExpect(status().isUnauthorized)
            .andExpect(jsonPath("$.code").value("INVALID_REFRESH_TOKEN"))
    }

    @Test
    fun `simultaneous refreshes of one token all get the same successor`() {
        val email = uniqueEmail()
        registerAndVerify(email)
        val first = login(email)

        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        try {
            val answers = (1..4).map {
                pool.submit<String> {
                    start.await()
                    refresh(first.refreshToken).refreshToken
                }
            }
            start.countDown()
            val successors = answers.map { it.get(30, TimeUnit.SECONDS) }.toSet()

            assertEquals(1, successors.size)
            refresh(successors.single())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `logout with a token whose refresh answer was lost still ends the session`() {
        val email = uniqueEmail()
        registerAndVerify(email)
        val first = login(email)
        val unseen = refresh(first.refreshToken)

        mockMvc.perform(
            post("/api/auth/logout")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"refreshToken":"${first.refreshToken}"}""")
        ).andExpect(status().isNoContent)

        mockMvc.perform(refreshRequest(unseen.refreshToken))
            .andExpect(status().isUnauthorized)
    }

    @Test
    fun `using a session restarts its full lifetime`() {
        val email = uniqueEmail()
        registerAndVerify(email)
        val first = login(email)
        val family = redis.opsForValue().get("rt:${sha256Hex(first.refreshToken)}")!!.substringAfter('|')
        // As if it had sat unused for all but its last minute.
        redis.expire("rtfam:$family", Duration.ofMinutes(1))
        redis.expire("rt:${sha256Hex(first.refreshToken)}", Duration.ofMinutes(1))

        val next = refresh(first.refreshToken)

        val renewed = jwtProperties.refreshExpiration.minusMinutes(1)
        val familyLeft = Duration.ofSeconds(redis.getExpire("rtfam:$family"))
        val tokenLeft = Duration.ofSeconds(redis.getExpire("rt:${sha256Hex(next.refreshToken)}"))
        assertTrue(familyLeft > renewed, "session lifetime after use was $familyLeft")
        assertTrue(tokenLeft > renewed, "token lifetime after use was $tokenLeft")
    }

    @Test
    fun `replay records expire within the replay window while the session keeps its lifetime`() {
        val email = uniqueEmail()
        registerAndVerify(email)
        val first = login(email)
        val family = redis.opsForValue().get("rt:${sha256Hex(first.refreshToken)}")!!.substringAfter('|')

        refresh(first.refreshToken)

        val replayLeft = Duration.ofSeconds(redis.getExpire("rtprev:${sha256Hex(first.refreshToken)}"))
        val sessionLeft = Duration.ofSeconds(redis.getExpire("rtfam:$family"))
        assertTrue(replayLeft <= jwtProperties.refreshReplayWindow, "replay record lived $replayLeft")
        assertTrue(sessionLeft > jwtProperties.refreshReplayWindow, "session lived only $sessionLeft")
    }

    @Test
    fun `logout revokes the refresh token`() {
        val email = uniqueEmail()
        registerAndVerify(email)
        val tokens = login(email)

        mockMvc.perform(
            post("/api/auth/logout")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"refreshToken":"${tokens.refreshToken}"}""")
        ).andExpect(status().isNoContent)

        mockMvc.perform(refreshRequest(tokens.refreshToken))
            .andExpect(status().isUnauthorized)
    }

    @Test
    fun `refresh rejects unknown tokens`() {
        mockMvc.perform(refreshRequest("not-a-real-token"))
            .andExpect(status().isUnauthorized)
    }

    private fun refresh(refreshToken: String): TokenPair {
        val result = mockMvc.perform(refreshRequest(refreshToken))
            .andExpect(status().isOk)
            .andReturn()
        val body = result.response.contentAsString
        return TokenPair(
            accessToken = JsonPath.read(body, "$.token"),
            refreshToken = JsonPath.read(body, "$.refreshToken")
        )
    }

    private fun refreshRequest(refreshToken: String) =
        post("/api/auth/refresh")
            .contentType(MediaType.APPLICATION_JSON)
            .content("""{"refreshToken":"$refreshToken"}""")
}
