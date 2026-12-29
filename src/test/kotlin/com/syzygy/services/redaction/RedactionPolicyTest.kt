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
            "https://<redacted>@h.com/p?access%5Ftoken=<redacted>&page=1#<redacted>",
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
            "https://h.com/?KEY=<redacted>&s_ig=<redacted>&keys=c#<redacted>",
            RedactionPolicy.redactUrl("https://h.com/?KEY=a&s_ig=b&keys=c#key=d&sig=e"),
        )
        assertEquals(mapOf("key" to "a", "sig" to "b"), RedactionPolicy.redactMap(mapOf("key" to "a", "sig" to "b")))
    }

    // The shared table: the same pairs are tested on all four platforms.
    private val pairs =
        listOf(
            "https://user:pw@h.test/p" to "https://<redacted>@h.test/p",
            "https://a@b@h.test/" to "https://<redacted>@h.test/",
            "https://h.test/a@b?x=1" to "https://h.test/a@b?x=1",
            "https://h.test?email=a@b.com" to "https://h.test?email=<redacted>",
            "https://h.test/p?token=abc&page=2" to "https://h.test/p?token=<redacted>&page=2",
            "https://h.test/p?ids=1,2&key=k1&sig=s1" to "https://h.test/p?ids=1,2&key=<redacted>&sig=<redacted>",
            "https://h.test/p?a=1;token=x" to "https://h.test/p?a=1;token=<redacted>",
            "https://h.test/p?access%5Ftoken=x" to "https://h.test/p?access%5Ftoken=<redacted>",
            "https://h.test/p?q=a+b&flag" to "https://h.test/p?q=a+b&flag",
            "https://h.test/#/cb?token=x" to "https://h.test/#<redacted>",
            "https://h.test/#" to "https://h.test/#",
            "https://h.test/p?token=<redacted>" to "https://h.test/p?token=<redacted>",
            "Failed GET https://h.test/p?api_key=abc (500)" to
                "Failed GET https://h.test/p?api_key=<redacted> (500)",
            "\"https://h.test/p?password=a,b}c\" done" to "\"https://h.test/p?password=<redacted>\" done",
            "from https://a.test/?otp=1 to wss://u@b.test/x" to
                "from https://a.test/?otp=<redacted> to wss://<redacted>@b.test/x",
            "1https://h.test/?token=x" to "1https://h.test/?token=<redacted>",
            "no url: token=abc" to "no url: token=abc",
        )

    // The shared table for logged strings that start with a URL.
    private val startingWithUrl =
        listOf(
            "https://h.test/p?password=correct horse" to "https://h.test/p?password=<redacted>",
            "https://h.test/p?password=a b&page=2" to "https://h.test/p?password=<redacted>&page=2",
            "https://user:my pass@h.test/p" to "https://<redacted>@h.test/p",
            "https://a.test/x then https://u:p@b.test/y" to "https://a.test/x then https://<redacted>@b.test/y",
            "https://h.test/p?page=2 returned 500" to "https://h.test/p?page=2 returned 500",
            "  https://h.test/?token=a b" to "  https://h.test/?token=<redacted>",
        )

    @Test
    fun `the shared pairs, as text and as logged values`() {
        (pairs + startingWithUrl).forEach { (input, output) ->
            assertEquals(output, RedactionPolicy.redactText(output), output)
            assertEquals(output, RedactionPolicy.redactText(input), input)
            assertEquals(output, RedactionPolicy.redact("note", input), input)
            assertEquals(mapOf("note" to output), RedactionPolicy.redactMap(mapOf("note" to input)), input)
        }
    }

    @Test
    fun `text that starts with anything else still ends a URL at a space or quote`() {
        listOf("see ", "1", "\"", "://").forEach { before ->
            assertEquals(
                "${before}https://h.test/?token=<redacted> b",
                RedactionPolicy.redactText("${before}https://h.test/?token=a b"),
            )
        }
    }

    @Test
    fun `strings that start with a URL are redacted in nested analytics values`() {
        startingWithUrl.forEach { (input, output) ->
            fun nested(text: String): Map<String, AnalyticsValue> {
                val inner = AnalyticsValue.obj("next" to AnalyticsValue.of(text))
                return mapOf("a" to AnalyticsValue.list(inner, AnalyticsValue.of(text)), "b" to AnalyticsValue.of(text))
            }
            assertEquals(nested(output), RedactionPolicy.redactValues(nested(input)), input)
        }
    }

    @Test
    fun `the shared URL pairs, as logged URLs`() {
        pairs.filter { (input, _) -> input.startsWith("https://") }.forEach { (input, output) ->
            assertEquals(output, RedactionPolicy.redactUrl(input), input)
        }
    }

    @Test
    fun `a URL on its own is not ended by a space, and redacting twice changes nothing`() {
        assertEquals(
            "https://h.test/p?password=<redacted>",
            RedactionPolicy.redactUrl("https://h.test/p?password=correct horse"),
        )
        val redacted = "https://<redacted>@h.test/p?token=<redacted>&page=2#<redacted>"
        assertEquals(redacted, RedactionPolicy.redactUrl(redacted))
        assertEquals("see $redacted now", RedactionPolicy.redactText("see $redacted now"))
        // The marker does not end the URL, so what follows it is still redacted.
        assertEquals(
            "https://<redacted>@h.test/p?token=<redacted>",
            RedactionPolicy.redactText("https://<redacted>@h.test/p?token=abc"),
        )
    }

    @Test
    fun `URLs in nested analytics strings are redacted`() {
        fun nested(url: String): Map<String, AnalyticsValue> {
            val inner = AnalyticsValue.obj("next" to AnalyticsValue.of(url))
            return mapOf("a" to AnalyticsValue.list(inner))
        }

        assertEquals(
            nested("https://h.test/#<redacted>"),
            RedactionPolicy.redactValues(nested("https://h.test/#x")),
        )
    }

    @Test
    fun `very long input is redacted in linear time`() {
        val size = 100_000

        fun filled(unit: String) = unit.repeat(size / unit.length + 1).take(size)

        val inputs =
            listOf("a", "a?", "?a", "a://", "@").map(::filled) +
                ("https://" + filled("abcdefgh")) +
                listOf("?", "?a=", "a=?", "=").map { "https://h/#" + filled(it) } +
                listOf("?", "?a=", "a=;", "&", "@").map { "https://h/?" + filled(it) } +
                listOf(" ", "a b", "https://", "&token= ", ";token= ", "@ ")
                    .map { "https://h.test/?token=" + filled(it) } +
                listOf(" ", "https://", " https://", "https://h.test/?token= ").map(::filled) +
                (filled(" ") + "https://h.test/?token=a b") +
                listOf("://", "1://", "a:// ", "a://b\"", "https://u@h/?token=x ", "text ").map(::filled)
        inputs.forEach { input ->
            val took =
                measureTime {
                    RedactionPolicy.redactUrl(input)
                    RedactionPolicy.redactUrl("see $input")
                    RedactionPolicy.redact(input, input)
                    RedactionPolicy.redactText(input)
                    RedactionPolicy.redactText("see $input now")
                }
            assertTrue(took < 1.seconds, "${input.take(12)}… took $took")
        }
    }
}
