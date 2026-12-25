package com.syzygy.services.internal

import org.json.JSONArray
import org.json.JSONObject

/** Small helpers over the platform's org.json parser. */
internal object Json {
    /** Parses a JSON object, or returns `null` when [text] is not one. */
    fun parseObject(text: String): Map<String, Any?>? =
        try {
            toMap(JSONObject(text))
        } catch (_: Exception) {
            null
        } catch (_: StackOverflowError) {
            null
        }

    private fun toMap(json: JSONObject): Map<String, Any?> =
        buildMap {
            json.keys().forEach { key -> put(key, fromJson(json.opt(key))) }
        }

    private fun fromJson(value: Any?): Any? =
        when (value) {
            null, JSONObject.NULL -> null
            is JSONObject -> toMap(value)
            is JSONArray -> (0 until value.length()).map { fromJson(value.opt(it)) }
            else -> value
        }

    private fun toJson(value: Any?): Any =
        when (value) {
            null -> JSONObject.NULL
            is Map<*, *> ->
                JSONObject().also { json ->
                    value.forEach { (k, v) -> json.put(k.toString(), toJson(v)) }
                }
            is Iterable<*> -> JSONArray().also { array -> value.forEach { array.put(toJson(it)) } }
            is Array<*> -> toJson(value.asList())
            is Number, is Boolean, is String -> value
            else -> value.toString()
        }

    /** The JSON text of [value]; strings are returned unchanged. */
    fun textOf(value: Any?): String =
        when (value) {
            is String -> value
            null -> "null"
            is Map<*, *>, is Iterable<*>, is Array<*> -> toJson(value).toString()
            else -> value.toString()
        }

    fun encodeObject(map: Map<String, String>): String = toJson(map).toString()
}
