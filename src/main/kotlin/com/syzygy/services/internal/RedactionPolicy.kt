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
            "passwd",
            "pwd",
            "passcode",
            "pin",
            "otp",
            "apisecret",
            "apitoken",
            "authtoken",
            "sessiontoken",
            "bearertoken",
            "privatetoken",
            "privatekey",
            "secretkey",
            "secretaccesskey",
            "accesskey",
            "csrftoken",
            "xcsrftoken",
            "xauthtoken",
            "devicetoken",
            "pushtoken",
            "fcmtoken",
            "codeverifier",
            "clientassertion",
            "assertion",
            "xgoogapikey",
            "subscriptionkey",
            "ocpapimsubscriptionkey",
            "signature",
            "xamzsignature",
            "xamzsecuritytoken",
            "xamzcredential",
            "cardnumber",
            "creditcard",
            "cvv",
            "cvc",
            "ssn",
        )

    // Too common as ordinary names to hide anywhere but in URL parameters.
    private val redactedParameterKeys = setOf("key", "sig")

    fun isSensitive(key: String): Boolean = normalize(key) in redactedKeys

    private fun isSensitiveParameter(key: String): Boolean {
        return isSensitive(key) || normalize(key) in redactedParameterKeys
    }

    private fun normalize(key: String): String = key.lowercase().replace("-", "").replace("_", "")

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
            if (hash >= 0) append('#').append(redactFragment(url.substring(hash + 1)))
        }
    }

    private fun redactParameters(parameters: String): String =
        parameters.split('&').joinToString("&") { pair ->
            val equals = pair.indexOf('=')
            if (equals < 0) return@joinToString pair
            val rawKey = pair.substring(0, equals)
            val key = runCatching { URLDecoder.decode(rawKey, "UTF-8") }.getOrDefault(rawKey)
            if (isSensitiveParameter(key)) "$rawKey=$REDACTED" else pair
        }

    // A fragment can carry its own query ("/cb?token=x"), so a key may also start after a '?'.
    private fun redactFragment(fragment: String): String =
        fragment.split('&').joinToString("&", transform = ::redactPart)

    private fun redactPart(part: String): String {
        var from = 0
        while (true) {
            val equals = part.indexOf('=', from)
            if (equals < 0) return part
            val rawKey = part.substring(maxOf(from, part.lastIndexOf('?', equals) + 1), equals)
            val key = runCatching { URLDecoder.decode(rawKey, "UTF-8") }.getOrDefault(rawKey)
            // Everything after a sensitive key is hidden, including any further '?'.
            if (isSensitiveParameter(key)) return part.substring(0, equals + 1) + REDACTED
            val next = part.indexOf('?', equals)
            if (next < 0) return part
            from = next + 1
        }
    }
}
