package com.syzygy.services.redaction

import com.syzygy.services.internal.RedactionPolicy
import com.syzygyhub.foundation.contracts.analytics.AnalyticsValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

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

    private val added =
        listOf(
            "passwd", "pwd", "passcode", "pin", "otp", "api_secret", "apiToken", "auth_token", "session-token",
            "bearerToken", "private_token", "private-key", "secretKey", "secret_access_key", "accessKey",
            "csrf_token", "X-CSRF-Token", "X-Auth-Token", "device_token", "pushToken", "fcm_token", "code_verifier",
            "client_assertion", "assertion", "x-goog-api-key", "subscription-key", "Ocp-Apim-Subscription-Key",
            "signature", "X-Amz-Signature", "X-Amz-Security-Token", "X-Amz-Credential", "card_number",
            "creditCard", "CVV", "cvc", "ssn",
        )

    @Test
    fun `the added keys are redacted in maps and URLs`() {
        added.forEach {
            assertEquals("<redacted>", RedactionPolicy.redact(it, "v"), it)
            assertEquals("https://h.com/?$it=<redacted>", RedactionPolicy.redactUrl("https://h.com/?$it=v"), it)
        }
        assertEquals(false, RedactionPolicy.isSensitive("pinned"))
    }

    @Test
    fun `key and sig are redacted only in URL parameters`() {
        assertEquals(
            "https://h.com/?KEY=<redacted>&s_ig=<redacted>&keys=c#key=<redacted>&sig=<redacted>",
            RedactionPolicy.redactUrl("https://h.com/?KEY=a&s_ig=b&keys=c#key=d&sig=e"),
        )
        assertEquals(mapOf("key" to "a", "sig" to "b"), RedactionPolicy.redactMap(mapOf("key" to "a", "sig" to "b")))
    }

    @Test
    fun `a secret after a question mark inside a fragment is hidden`() {
        val cases =
            mapOf(
                "https://h/#/cb?token=x" to "https://h/#/cb?token=<redacted>",
                "https://h/#/cb?page=1&sig=s" to "https://h/#/cb?page=1&sig=<redacted>",
                "https://h/#/cb?key=k" to "https://h/#/cb?key=<redacted>",
                "https://h/#next=/cb?access%5Ftoken=x" to "https://h/#next=/cb?access%5Ftoken=<redacted>",
                "https://h/#a=1?b=2?pwd=p?q" to "https://h/#a=1?b=2?pwd=<redacted>",
                "https://h/#token=ab?cd" to "https://h/#token=<redacted>",
                "https://h/#/cb?page=1" to "https://h/#/cb?page=1",
            )
        cases.forEach { (url, expected) -> assertEquals(expected, RedactionPolicy.redactUrl(url), url) }
    }

    @Test
    fun `very long input is redacted in linear time`() {
        val size = 100_000

        fun filled(unit: String) = unit.repeat(size / unit.length + 1).take(size)

        val inputs =
            listOf("a", "a?", "?a", "a://", "@").map(::filled) +
                ("https://" + filled("abcdefgh")) +
                listOf("?", "?a=", "a=?", "=").map { "https://h/#" + filled(it) }
        inputs.forEach { input ->
            val took =
                measureTime {
                    RedactionPolicy.redactUrl(input)
                    RedactionPolicy.redactUrl("see $input")
                    RedactionPolicy.redact(input, input)
                }
            assertTrue(took < 1.seconds, "${input.take(12)}… took $took")
        }
    }
}
