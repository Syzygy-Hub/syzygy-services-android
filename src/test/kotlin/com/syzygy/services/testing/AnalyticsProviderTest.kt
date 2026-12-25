package com.syzygy.services.testing

import com.syzygyhub.foundation.contracts.analytics.AnalyticsEvent
import com.syzygyhub.foundation.contracts.analytics.AnalyticsValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AnalyticsProviderTest {
    @Test
    fun `track event does not throw`() {
        val provider = ConsoleAnalyticsProvider()
        provider.track(AnalyticsEvent("user.signed_in", mapOf("method" to AnalyticsValue.of("email"))))
    }

    @Test
    fun `sessionId is non-null and non-empty`() {
        val provider = ConsoleAnalyticsProvider()
        assertNotNull(provider.sessionId)
        assertTrue(provider.sessionId.isNotEmpty())
    }

    @Test
    fun `each ConsoleAnalyticsProvider has a unique sessionId`() {
        val p1 = ConsoleAnalyticsProvider()
        val p2 = ConsoleAnalyticsProvider()
        assertTrue(p1.sessionId != p2.sessionId)
    }

    @Test
    fun `identify stores userId and traits`() {
        val provider = ConsoleAnalyticsProvider()
        provider.identify("user-42", mapOf("plan" to AnalyticsValue.of("pro")))
        assertEquals("user-42", provider.getCurrentUserId())
        assertEquals(AnalyticsValue.of("pro"), provider.getUserProperties()["plan"])
    }

    @Test
    fun `reset clears userId and traits`() {
        val provider = ConsoleAnalyticsProvider()
        provider.identify("user-1", mapOf("foo" to AnalyticsValue.of("bar")))
        provider.reset()
        assertNull(provider.getCurrentUserId())
        assertTrue(provider.getUserProperties().isEmpty())
    }

    @Test
    fun `trackScreen prints screen viewed with its properties`() {
        val captured = mutableListOf<String>()
        val provider = ConsoleAnalyticsProvider(debugLogging = true, output = { captured.add(it) })
        provider.trackScreen("HomeScreen", mapOf("source" to AnalyticsValue.of("deeplink")))
        val line = captured.single()
        assertTrue("screen.viewed" in line && "HomeScreen" in line && "deeplink" in line, line)
    }

    @Test
    fun `nothing is printed unless debug logging is on`() {
        val captured = mutableListOf<String>()
        val provider = ConsoleAnalyticsProvider(output = { captured.add(it) })
        provider.track(AnalyticsEvent("e"))
        provider.identify("u", emptyMap())
        provider.reset()
        assertTrue(captured.isEmpty())
    }

    @Test
    fun `getUserProperties returns traits set by identify`() {
        val provider = ConsoleAnalyticsProvider()
        provider.identify("u1", mapOf("tier" to AnalyticsValue.of("gold"), "region" to AnalyticsValue.of("us")))
        val props = provider.getUserProperties()
        assertEquals(AnalyticsValue.of("gold"), props["tier"])
        assertEquals(AnalyticsValue.of("us"), props["region"])
    }

    // ------------------------------------------------------------------
    // ITEM 4 — Session ID consistency tests
    // ------------------------------------------------------------------

    @Test
    fun `sessionId is present in initial state`() {
        val provider = ConsoleAnalyticsProvider()
        assertNotNull(provider.sessionId)
        assertTrue(provider.sessionId.isNotEmpty())
    }

    @Test
    fun `sessionId changes after reset()`() {
        val provider = ConsoleAnalyticsProvider()
        val beforeReset = provider.sessionId
        provider.reset()
        val afterReset = provider.sessionId
        assertTrue(beforeReset != afterReset, "sessionId must change after reset()")
    }

    @Test
    fun `sessionId remains stable between multiple tracks without reset`() {
        val provider = ConsoleAnalyticsProvider()
        val id1 = provider.sessionId
        provider.track(AnalyticsEvent("e1", emptyMap()))
        provider.track(AnalyticsEvent("e2", emptyMap()))
        assertEquals(id1, provider.sessionId, "sessionId must not change between tracks")
    }

    // ------------------------------------------------------------------
    // HI-06 — PII redaction tests
    // ------------------------------------------------------------------

    @Test
    fun `identify does not log userId in plain text`() {
        val captured = mutableListOf<String>()
        val provider = ConsoleAnalyticsProvider(debugLogging = true, output = { captured.add(it) })

        provider.identify("test@example.com", mapOf("email" to AnalyticsValue.of("test@example.com")))
        provider.track(AnalyticsEvent("e", mapOf("user_id" to AnalyticsValue.of("test@example.com"))))

        val output = captured.joinToString()
        assertTrue("test@example.com" !in output, "Plain-text PII must not appear in log output")
        assertTrue("<redacted>" in output, "Redaction sentinel must appear in log output")
    }
}
