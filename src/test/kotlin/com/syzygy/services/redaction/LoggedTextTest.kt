package com.syzygy.services.redaction

import com.syzygy.services.networking.OkHttpNetworkClient
import com.syzygy.services.support.SpyLogger
import com.syzygy.services.testing.ConsoleAnalyticsProvider
import com.syzygy.services.testing.ConsoleCrashReporter
import com.syzygyhub.foundation.contracts.analytics.AnalyticsEvent
import com.syzygyhub.foundation.contracts.analytics.AnalyticsValue
import com.syzygyhub.foundation.contracts.network.NetworkMethod
import com.syzygyhub.foundation.contracts.network.NetworkRequest
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val URL = "https://ann:pw1@h.test/p?token=t2#f3"
private const val SAFE = "https://<redacted>@h.test/p?token=<redacted>#<redacted>"

class LoggedTextTest {
    private fun assertRedacted(logged: String) {
        assertTrue(SAFE in logged, logged)
        listOf("pw1", "t2", "f3").forEach { assertFalse(it in logged, logged) }
    }

    @Test
    fun `crash reports redact error messages, breadcrumbs, metadata and custom keys`() {
        val lines = mutableListOf<String>()
        val reporter = ConsoleCrashReporter().apply { logger = lines::add }

        reporter.leaveBreadcrumb("GET $URL failed", mapOf("page" to URL))
        reporter.setCustomKey("last", URL)
        reporter.recordError(IOException("unexpected end of stream on $URL"), mapOf("from" to URL))
        reporter.reportCrash("crashed on $URL")

        lines.forEach(::assertRedacted)
    }

    @Test
    fun `analytics redacts event names, properties and traits`() {
        val lines = mutableListOf<String>()
        val analytics = ConsoleAnalyticsProvider(debugLogging = true, output = lines::add)
        val values = mapOf("link" to AnalyticsValue.of("see $URL"))

        analytics.track(AnalyticsEvent("opened $URL", values))
        analytics.identify("u", values)

        lines.forEach(::assertRedacted)
    }

    @Test
    fun `the network client redacts header values and the cause it logs`() =
        runBlocking<Unit> {
            val logger = SpyLogger()
            val failing = Interceptor { throw IOException("cannot reach $URL") }
            val client =
                OkHttpNetworkClient(
                    maxRetries = 0,
                    logger = logger,
                    client = OkHttpClient.Builder().addInterceptor(failing).build(),
                )

            assertFailsWith<Exception> {
                client.execute(NetworkRequest("https://h.test/x", NetworkMethod.GET, mapOf("Referer" to URL)))
            }

            assertRedacted(logger.dump())
            val error = logger.entries.mapNotNull { it.error }.single()
            assertRedacted(error.stackTraceToString())
        }
}
