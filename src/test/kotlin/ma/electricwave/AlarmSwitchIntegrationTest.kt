package ma.electricwave

import com.jayway.jsonpath.JsonPath
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The per-site switches for each alarm kind, from both sides of the app.
 *
 * A client switches the sites they have claimed; an administrator switches any site. Either way
 * a switch touches only the kinds it names, and the limit behind a switched-off kind survives.
 */
@MobileApiIntegrationTest
class AlarmSwitchIntegrationTest : ApiTestSupport() {

    @Test
    fun `a client switches one kind off for a site they hold, and the others stay as they were`() {
        val key = uniqueKey()
        val resource = uniqueResource()
        createAccessKey(resource, key)
        val client = clientHolding(key, "switch")

        switches(client, resource, """{"overPowerEnabled":false}""")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.overPowerEnabled").value(false))
            .andExpect(jsonPath("$.underVoltageEnabled").value(true))
            .andExpect(jsonPath("$.phaseWarningEnabled").value(true))
            .andExpect(jsonPath("$.phaseCriticalEnabled").value(true))

        // A later change to another kind leaves over-power where it was.
        switches(client, resource, """{"phaseWarningEnabled":false}""")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.overPowerEnabled").value(false))
            .andExpect(jsonPath("$.phaseWarningEnabled").value(false))

        // The list the app reads shows the same state.
        mockMvc.perform(
            get("/api/me/alarms/thresholds").header(HttpHeaders.AUTHORIZATION, "Bearer $client")
        ).andExpect(status().isOk)
            .andExpect(jsonPath("$[0].overPowerEnabled").value(false))
            .andExpect(jsonPath("$[0].phaseWarningEnabled").value(false))
            .andExpect(jsonPath("$[0].phaseCriticalEnabled").value(true))
    }

    @Test
    fun `a switched-off limit is kept, so switching the kind back on restores it`() {
        val key = uniqueKey()
        val resource = uniqueResource()
        createAccessKey(resource, key)
        val client = clientHolding(key, "keep")

        mockMvc.perform(
            put("/api/me/alarms/thresholds/$resource")
                .header(HttpHeaders.AUTHORIZATION, "Bearer $client")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"maxPower":150000,"minVoltage":220}""")
        ).andExpect(status().isOk)

        switches(client, resource, """{"overPowerEnabled":false}""").andExpect(status().isOk)

        switches(client, resource, """{"overPowerEnabled":true}""")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.overPowerEnabled").value(true))
            .andExpect(jsonPath("$.maxPower").value(150_000.0))
            .andExpect(jsonPath("$.minVoltage").value(220.0))
    }

    @Test
    fun `a client cannot switch alarms for a site they have not claimed`() {
        val resource = uniqueResource()
        createAccessKey(resource, uniqueKey())
        // The stranger holds a different site, which must not open this one.
        val otherKey = uniqueKey()
        createAccessKey(uniqueResource(), otherKey)
        val stranger = clientHolding(otherKey, "stranger")

        switches(stranger, resource, """{"overPowerEnabled":false}""")
            .andExpect(status().isNotFound)
    }

    @Test
    fun `an administrator's switch is audited, and a client is refused the admin route`() {
        val auth = "Bearer ${adminLogin().accessToken}"
        val resource = uniqueResource()
        val id = createAccessKey(resource, uniqueKey())

        mockMvc.perform(
            put("/api/admin/alarms/switches/$id")
                .header(HttpHeaders.AUTHORIZATION, auth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"underVoltageEnabled":false}""")
        ).andExpect(status().isOk)
            .andExpect(jsonPath("$.underVoltageEnabled").value(false))
            .andExpect(jsonPath("$.overPowerEnabled").value(true))

        val audited = auditEvents("ALARM_SWITCHES_UPDATED", auth, resource)
        assertEquals(1, audited.size)
        assertEquals("admin@electricwave.local", audited.single()["actorEmail"])
        assertEquals(false, (audited.single()["details"] as Map<*, *>)["underVoltageEnabled"])

        val otherKey = uniqueKey()
        createAccessKey(uniqueResource(), otherKey)
        val client = clientHolding(otherKey, "refused")
        mockMvc.perform(
            put("/api/admin/alarms/switches/$id")
                .header(HttpHeaders.AUTHORIZATION, "Bearer $client")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"underVoltageEnabled":true}""")
        ).andExpect(status().isForbidden)
    }

    @Test
    fun `the site-wide switch leaves each kind's own setting alone, and switching back on restores it`() {
        val key = uniqueKey()
        val resource = uniqueResource()
        createAccessKey(resource, key)
        val client = clientHolding(key, "master")

        switches(client, resource, """{"underVoltageEnabled":false}""").andExpect(status().isOk)

        switches(client, resource, """{"alarmsEnabled":false}""")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.alarmsEnabled").value(false))
            .andExpect(jsonPath("$.underVoltageEnabled").value(false))
            .andExpect(jsonPath("$.overPowerEnabled").value(true))

        // Back on: the kind that was off is still off, and nothing else was touched.
        switches(client, resource, """{"alarmsEnabled":true}""")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.alarmsEnabled").value(true))
            .andExpect(jsonPath("$.underVoltageEnabled").value(false))
    }

    @Test
    fun `an administrator's site-wide switch is audited`() {
        val auth = "Bearer ${adminLogin().accessToken}"
        val resource = uniqueResource()
        val id = createAccessKey(resource, uniqueKey())

        mockMvc.perform(
            put("/api/admin/alarms/switches/$id")
                .header(HttpHeaders.AUTHORIZATION, auth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"alarmsEnabled":false}""")
        ).andExpect(status().isOk)
            .andExpect(jsonPath("$.alarmsEnabled").value(false))
            .andExpect(jsonPath("$.overPowerEnabled").value(true))

        val audited = auditEvents("ALARM_SWITCHES_UPDATED", auth, resource)
        assertEquals(1, audited.size)
        assertEquals(false, (audited.single()["details"] as Map<*, *>)["alarmsEnabled"])
    }

    /** A client that has claimed the site behind [key], through the same path the app takes. */
    private fun clientHolding(key: String, prefix: String): String {
        val email = uniqueEmail(prefix)
        registerAndVerify(email)
        val token = login(email).accessToken
        mockMvc.perform(
            post("/api/me/keys")
                .header(HttpHeaders.AUTHORIZATION, "Bearer $token")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"key":"$key"}""")
        ).andExpect(status().isCreated)
        return token
    }

    private fun switches(token: String, resource: String, body: String): ResultActions =
        mockMvc.perform(
            put("/api/me/alarms/switches/$resource")
                .header(HttpHeaders.AUTHORIZATION, "Bearer $token")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)
        )

    private fun auditEvents(eventType: String, auth: String, resource: String): List<Map<String, Any?>> {
        val body = mockMvc.perform(
            get("/api/admin/audit")
                .param("eventType", eventType)
                .param("size", "100")
                .header(HttpHeaders.AUTHORIZATION, auth)
        ).andExpect(status().isOk)
            .andReturn().response.contentAsString
        return JsonPath.read<List<Map<String, Any?>>>(body, "$.content")
            .filter { it["resource"] == resource }
    }

    private fun uniqueResource(): String =
        "switch-${UUID.randomUUID().toString().substring(0, 8)}"

    private fun uniqueKey(): String =
        UUID.randomUUID().toString().replace("-", "")
}
