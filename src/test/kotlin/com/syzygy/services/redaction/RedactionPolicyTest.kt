package com.syzygy.services.redaction

import com.syzygy.services.internal.RedactionPolicy
import com.syzygyhub.foundation.contracts.analytics.AnalyticsValue
import kotlin.test.Test
import kotlin.test.assertEquals

class RedactionPolicyTest {
    @Test
    fun `keys match ignoring case, hyphens and underscores`() {
        val keys =
            listOf("Authorization", "X-API-Key", "access_token", "refreshToken", "Set-Cookie", "USER_ID", "session-id")
        keys.forEach { assertEquals(true, RedactionPolicy.isSensitive(it), it) }
        assertEquals(false, RedactionPolicy.isSensitive("page"))
    }

    @Test
    fun `URL userinfo, query and fragment are redacted`() {
        assertEquals(
            "https://<redacted>@h.com/p?access%5Ftoken=<redacted>&page=1#id_token=<redacted>",
            RedactionPolicy.redactUrl("https://u:pw@h.com/p?access%5Ftoken=abc&page=1#id_token=zzz"),
        )
        assertEquals("https://h.com/a@b", RedactionPolicy.redactUrl("https://h.com/a@b"))
    }

    @Test
    fun `nested analytics values are redacted`() {
        val nested =
            mapOf(
                "a" to AnalyticsValue.list(AnalyticsValue.obj("password" to AnalyticsValue.of("p"))),
                "Email" to AnalyticsValue.of("e"),
            )
        val redacted = AnalyticsValue.of("<redacted>")
        assertEquals(
            mapOf("a" to AnalyticsValue.list(AnalyticsValue.obj("password" to redacted)), "Email" to redacted),
            RedactionPolicy.redactValues(nested),
        )
    }
}
