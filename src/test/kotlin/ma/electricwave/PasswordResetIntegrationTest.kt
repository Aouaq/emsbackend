package ma.electricwave

import com.jayway.jsonpath.JsonPath
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import kotlin.test.assertEquals
import kotlin.test.assertNull

@MobileApiIntegrationTest
class PasswordResetIntegrationTest : ApiTestSupport() {

    @Test
    fun `forgot password is neutral for unknown emails`() {
        val body = mockMvc.perform(
            post("/api/auth/password/forgot")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"email":"${uniqueEmail("unknown")}"}""")
        ).andExpect(status().isAccepted)
            .andReturn().response.contentAsString

        assertNull(JsonPath.read(body, "$.devResetCode"))
    }

    @Test
    fun `forgot password does not issue a code for unverified accounts`() {
        val email = uniqueEmail("unverified-reset")
        register(email)

        val body = mockMvc.perform(
            post("/api/auth/password/forgot")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"email":"$email"}""")
        ).andExpect(status().isAccepted)
            .andReturn().response.contentAsString

        assertNull(JsonPath.read(body, "$.devResetCode"))
    }

    @Test
    fun `resets the password and revokes refresh tokens`() {
        val email = uniqueEmail("reset")
        registerAndVerify(email)
        val tokens = login(email)
        val code = forgot(email)
        val newPassword = "ResetPassw0rd!"

        mockMvc.perform(
            post("/api/auth/password/reset")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"email":"$email","code":"$code","newPassword":"$newPassword"}""")
        ).andExpect(status().isNoContent)

        mockMvc.perform(
            post("/api/auth/refresh")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"refreshToken":"${tokens.refreshToken}"}""")
        ).andExpect(status().isUnauthorized)

        mockMvc.perform(
            post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"email":"$email","password":"$DEFAULT_PASSWORD"}""")
        ).andExpect(status().isUnauthorized)

        login(email, newPassword)
    }

    @Test
    fun `rejects invalid and exhausted reset codes`() {
        val email = uniqueEmail("badreset")
        registerAndVerify(email)
        val code = forgot(email)
        val wrong = if (code == "000000") "111111" else "000000"

        repeat(5) {
            mockMvc.perform(
                post("/api/auth/password/reset")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"email":"$email","code":"$wrong","newPassword":"AnotherPassw0rd!"}""")
            ).andExpect(status().isBadRequest)
                .andExpect(jsonPath("$.code").value("INVALID_CODE"))
        }

        mockMvc.perform(
            post("/api/auth/password/reset")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"email":"$email","code":"$code","newPassword":"AnotherPassw0rd!"}""")
        ).andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.code").value("INVALID_CODE"))

        mockMvc.perform(
            post("/api/auth/password/reset")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"email":"${uniqueEmail("missing")}","code":"123456","newPassword":"AnotherPassw0rd!"}""")
        ).andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.code").value("INVALID_CODE"))
    }

    @Test
    fun `reset reports a short code as VALIDATION_FAILED`() {
        // The request's `code` field fails its size check. Its message must not replace the
        // problem's own `code`, which is what the app switches on.
        reset(uniqueEmail("reset-short"), "12345", "short")
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
            .andExpect(jsonPath("$.detail").value("Validation failed"))
            // A field whose name is not a problem member still reports its message at the top level.
            .andExpect(jsonPath("$.newPassword").exists())
    }

    @Test
    fun `verify accepts a valid reset code`() {
        val email = uniqueEmail("verify-reset")
        registerAndVerify(email)
        val code = forgot(email)

        verifyResetCode(email, code)
            .andExpect(status().isNoContent)
            .andExpect(content().string(""))
    }

    @Test
    fun `verify rejects a wrong reset code without spending it`() {
        val email = uniqueEmail("verify-wrong")
        registerAndVerify(email)
        val code = forgot(email)

        verifyResetCode(email, wrongCodeFor(code))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.code").value("INVALID_CODE"))

        verifyResetCode(email, code).andExpect(status().isNoContent)
    }

    @Test
    fun `verify answers an unknown email exactly like a wrong code`() {
        val email = uniqueEmail("verify-known")
        registerAndVerify(email)
        val wrong = wrongCodeFor(forgot(email))

        val wrongCode = verifyResetCode(email, wrong)
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.code").value("INVALID_CODE"))
            .andReturn().response.contentAsString
        val unknownEmail = verifyResetCode(uniqueEmail("verify-missing"), wrong)
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.code").value("INVALID_CODE"))
            .andReturn().response.contentAsString

        // Identical bodies: the code screen must not reveal which emails have accounts.
        assertEquals(wrongCode, unknownEmail)
    }

    @Test
    fun `a verified reset code still resets the password`() {
        val email = uniqueEmail("verify-then-reset")
        registerAndVerify(email)
        val code = forgot(email)
        val newPassword = "ResetPassw0rd!"

        verifyResetCode(email, code).andExpect(status().isNoContent)
        reset(email, code, newPassword).andExpect(status().isNoContent)

        login(email, newPassword)
        // The reset consumed the code, so it no longer verifies either.
        verifyResetCode(email, code)
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.code").value("INVALID_CODE"))
    }

    @Test
    fun `wrong codes at verify and reset share one attempt limit`() {
        val email = uniqueEmail("verify-exhaust")
        registerAndVerify(email)
        val code = forgot(email)
        val wrong = wrongCodeFor(code)

        repeat(4) {
            verifyResetCode(email, wrong).andExpect(status().isBadRequest)
        }
        // The fifth wrong code, sent to the other endpoint, deletes the code.
        reset(email, wrong, "AnotherPassw0rd!").andExpect(status().isBadRequest)

        verifyResetCode(email, code)
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.code").value("INVALID_CODE"))
        reset(email, code, "AnotherPassw0rd!")
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.code").value("INVALID_CODE"))
    }

    @Test
    fun `verify refuses a disabled account as the reset would`() {
        val email = uniqueEmail("verify-disabled")
        registerAndVerify(email)
        val code = forgot(email)
        disable(email)

        verifyResetCode(email, code)
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.code").value("ACCOUNT_DISABLED"))
        reset(email, code, "AnotherPassw0rd!")
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.code").value("ACCOUNT_DISABLED"))
    }

    @Test
    fun `verify validates the email and the code length`() {
        verifyResetCode("not-an-email", "123456")
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))

        verifyResetCode(uniqueEmail("verify-short"), "12345")
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
    }

    private fun forgot(email: String): String {
        val body = mockMvc.perform(
            post("/api/auth/password/forgot")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"email":"$email"}""")
        ).andExpect(status().isAccepted)
            .andReturn().response.contentAsString
        return JsonPath.read(body, "$.devResetCode")
    }

    private fun verifyResetCode(email: String, code: String): ResultActions =
        mockMvc.perform(
            post("/api/auth/password/reset/verify")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"email":"$email","code":"$code"}""")
        )

    private fun reset(email: String, code: String, newPassword: String): ResultActions =
        mockMvc.perform(
            post("/api/auth/password/reset")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"email":"$email","code":"$code","newPassword":"$newPassword"}""")
        )

    private fun wrongCodeFor(code: String): String = if (code == "000000") "111111" else "000000"

    private fun disable(email: String) {
        val admin = "Bearer ${adminLogin().accessToken}"
        val users = mockMvc.perform(
            get("/api/admin/users")
                .header(HttpHeaders.AUTHORIZATION, admin)
                .param("query", email)
        ).andExpect(status().isOk).andReturn().response.contentAsString
        val userId = JsonPath.read<Number>(users, "$.content[0].id").toLong()

        mockMvc.perform(
            post("/api/admin/users/$userId/disable").header(HttpHeaders.AUTHORIZATION, admin)
        ).andExpect(status().isOk)
    }
}
