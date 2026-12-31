package com.syzygy.services.internal

import com.syzygyhub.foundation.contracts.analytics.AnalyticsValue
import java.net.URLDecoder
import java.util.Collections
import java.util.IdentityHashMap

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

    /** The value for a log line: hidden under a sensitive [key], else with any URL in it redacted. */
    fun redact(
        key: String,
        value: String,
    ): String = if (isSensitive(key)) REDACTED else redactText(value)

    fun redactMap(map: Map<String, String>): Map<String, String> = map.mapValues { (key, value) -> redact(key, value) }

    fun redactValues(map: Map<String, AnalyticsValue>): Map<String, AnalyticsValue> =
        map.mapValues { (key, value) ->
            if (isSensitive(key)) AnalyticsValue.StringValue(REDACTED) else redactValue(value)
        }

    private fun redactValue(value: AnalyticsValue): AnalyticsValue =
        when (value) {
            is AnalyticsValue.StringValue -> AnalyticsValue.StringValue(redactText(value.value))
            is AnalyticsValue.ObjectValue -> AnalyticsValue.ObjectValue(redactValues(value.values))
            is AnalyticsValue.ListValue -> AnalyticsValue.ListValue(value.values.map(::redactValue))
            else -> value
        }

    /**
     * Redacts every URL inside [text]: a scheme, `://` and everything up to white space,
     * a quote, `<` or `>`. A [text] that starts with a URL is first redacted as one URL, so
     * a space in a secret does not end it. An existing [REDACTED] is part of the URL, so
     * redacting twice changes nothing. The rest of the text is kept. Takes linear time.
     */
    fun redactText(text: String): String = redactUrlsIn(if (startsWithUrl(text)) redactUrl(text) else text)

    /** The stack trace of [error], redacted; a message in it that starts with a URL counts as text of its own. */
    fun redactTrace(error: Throwable): String {
        val messages = mutableSetOf<String>()
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        val left = ArrayDeque(listOf(error))
        while (left.isNotEmpty()) {
            val next = left.removeFirst()
            if (!seen.add(next)) continue
            next.message?.takeIf(::startsWithUrl)?.let(messages::add)
            next.cause?.let(left::add)
            left.addAll(next.suppressed)
        }
        // Longest first, so a message inside another one does not split it.
        val trace =
            messages.sortedByDescending { it.length }
                .fold(error.stackTraceToString()) { text, message -> text.replace(message, redactText(message)) }
        return redactUrlsIn(trace)
    }

    // After any white space: a letter, more scheme characters, then "://".
    private fun startsWithUrl(text: String): Boolean {
        val start = text.indexOfFirst { !it.isWhitespace() }
        if (start < 0 || !isAsciiLetter(text[start])) return false
        var end = start
        while (end < text.length && isSchemeCharacter(text[end])) end++
        return text.startsWith("://", end)
    }

    private fun redactUrlsIn(text: String): String {
        val result = StringBuilder()
        var copied = 0
        var search = 0
        while (true) {
            val separator = text.indexOf("://", search)
            if (separator < 0) break
            var start = separator
            while (start > copied && isSchemeCharacter(text[start - 1])) start--
            while (start < separator && !isAsciiLetter(text[start])) start++
            var end = separator + 3
            if (start < separator) {
                while (end < text.length) {
                    if (text.startsWith(REDACTED, end)) {
                        end += REDACTED.length
                    } else if (endsUrl(text[end])) {
                        break
                    } else {
                        end++
                    }
                }
                result.append(text, copied, start).append(redactUrl(text.substring(start, end)))
                copied = end
            }
            search = end
        }
        return if (copied == 0) text else result.append(text, copied, text.length).toString()
    }

    /**
     * Redacts userinfo, the values of sensitive query parameters and the whole fragment of one URL.
     * The whole string is the URL: a space or a quote does not end it.
     */
    fun redactUrl(url: String): String {
        val safe = redactUserInfo(url)
        val hash = safe.indexOf('#')
        val beforeFragment = if (hash < 0) safe else safe.substring(0, hash)
        val question = beforeFragment.indexOf('?')
        return buildString {
            if (question < 0) {
                append(beforeFragment)
            } else {
                append(beforeFragment, 0, question + 1)
                append(beforeFragment.substring(question + 1).split('&').joinToString("&", transform = ::redactPart))
            }
            if (hash >= 0) {
                append('#')
                if (hash < safe.lastIndex) append(REDACTED)
            }
        }
    }

    // Everything before the last '@' of the authority, which ends at the first '/', '?' or '#'.
    private fun redactUserInfo(url: String): String {
        val separator = url.indexOf("://")
        if (separator < 0) return url
        val scheme = url.substring(0, separator).trimStart()
        if (!scheme.all(::isSchemeCharacter) || scheme.none(::isAsciiLetter)) return url
        val start = separator + 3
        val end = url.indexOfAny(charArrayOf('/', '?', '#'), start).let { if (it < 0) url.length else it }
        val at = url.lastIndexOf('@', end - 1)
        return if (at < start) url else url.substring(0, start) + REDACTED + url.substring(at)
    }

    // One '&'-separated part of a query. A name also starts after ';' or '?'.
    private fun redactPart(part: String): String {
        var name = 0
        part.forEachIndexed { index, character ->
            if (character == ';' || character == '?') {
                name = index + 1
            } else if (character == '=' && name >= 0) {
                val raw = part.substring(name, index)
                val key = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
                if (isSensitiveParameter(key)) return part.substring(0, index + 1) + REDACTED
                // Now in a value: no name until the next delimiter.
                name = -1
            }
        }
        return part
    }

    private fun isAsciiLetter(character: Char): Boolean = character in 'a'..'z' || character in 'A'..'Z'

    private fun isSchemeCharacter(character: Char): Boolean =
        isAsciiLetter(character) || character in '0'..'9' || character == '+' || character == '.' || character == '-'

    private fun endsUrl(character: Char): Boolean = character.isWhitespace() || character in "\"'<>"
}
