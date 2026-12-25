package com.syzygy.services.internal

import com.syzygyhub.foundation.contracts.analytics.AnalyticsValue
import java.net.URLDecoder

/** The one redaction list and helper for headers, URLs, analytics and crash data. */
internal object RedactionPolicy {
    const val REDACTED = "<redacted>"

    // Compared after lower-casing and removing '-' and '_'.
    private val redactedKeys =
        setOf(
            "authorization",
            "proxyauthorization",
            "cookie",
            "setcookie",
            "xapikey",
            "apikey",
            "token",
            "accesstoken",
            "refreshtoken",
            "idtoken",
            "password",
            "secret",
            "clientsecret",
            "email",
            "userid",
            "uid",
            "traits",
            "sessionid",
        )

    fun isSensitive(key: String): Boolean = key.lowercase().replace("-", "").replace("_", "") in redactedKeys

    fun redact(
        key: String,
        value: String,
    ): String = if (isSensitive(key)) REDACTED else value

    fun redactMap(map: Map<String, String>): Map<String, String> = map.mapValues { (key, value) -> redact(key, value) }

    fun redactValues(map: Map<String, AnalyticsValue>): Map<String, AnalyticsValue> =
        map.mapValues { (key, value) ->
            if (isSensitive(key)) AnalyticsValue.StringValue(REDACTED) else redactValue(value)
        }

    private fun redactValue(value: AnalyticsValue): AnalyticsValue =
        when (value) {
            is AnalyticsValue.ObjectValue -> AnalyticsValue.ObjectValue(redactValues(value.values))
            is AnalyticsValue.ListValue -> AnalyticsValue.ListValue(value.values.map(::redactValue))
            else -> value
        }

    /** Redacts userinfo and the values of sensitive query and fragment parameters. */
    fun redactUrl(url: String): String {
        val hash = url.indexOf('#')
        val beforeFragment = if (hash < 0) url else url.substring(0, hash)
        val question = beforeFragment.indexOf('?')
        var base = if (question < 0) beforeFragment else beforeFragment.substring(0, question)
        base = base.replace(Regex("^([a-zA-Z][a-zA-Z0-9+.-]*://)[^/]*@"), "$1$REDACTED@")
        return buildString {
            append(base)
            if (question >= 0) append('?').append(redactParameters(beforeFragment.substring(question + 1)))
            if (hash >= 0) append('#').append(redactParameters(url.substring(hash + 1)))
        }
    }

    private fun redactParameters(parameters: String): String =
        parameters.split('&').joinToString("&") { pair ->
            val equals = pair.indexOf('=')
            if (equals < 0) return@joinToString pair
            val rawKey = pair.substring(0, equals)
            val key = runCatching { URLDecoder.decode(rawKey, "UTF-8") }.getOrDefault(rawKey)
            if (isSensitive(key)) "$rawKey=$REDACTED" else pair
        }
}
