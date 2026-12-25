package com.syzygy.services.support

import android.content.SharedPreferences
import com.syzygyhub.foundation.contracts.logging.LogEntry
import com.syzygyhub.foundation.contracts.logging.LoggerProtocol
import java.util.concurrent.ConcurrentHashMap

class FakeSharedPreferences : SharedPreferences {
    val values = ConcurrentHashMap<String, Any>()
    var failCommits = false

    override fun getAll(): MutableMap<String, *> = HashMap(values)

    override fun getString(
        key: String,
        defValue: String?,
    ): String? = values[key] as? String ?: defValue

    override fun getStringSet(
        key: String,
        defValues: MutableSet<String>?,
    ): MutableSet<String>? = defValues

    override fun getInt(
        key: String,
        defValue: Int,
    ): Int = defValue

    override fun getLong(
        key: String,
        defValue: Long,
    ): Long = defValue

    override fun getFloat(
        key: String,
        defValue: Float,
    ): Float = defValue

    override fun getBoolean(
        key: String,
        defValue: Boolean,
    ): Boolean = defValue

    override fun contains(key: String): Boolean = values.containsKey(key)

    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

    override fun edit(): SharedPreferences.Editor =
        object : SharedPreferences.Editor {
            private val changes = LinkedHashMap<String, Any?>()

            override fun putString(
                key: String,
                value: String?,
            ) = apply { changes[key] = value }

            override fun remove(key: String) = apply { changes[key] = null }

            override fun putStringSet(
                key: String,
                values: MutableSet<String>?,
            ) = this

            override fun putInt(
                key: String,
                value: Int,
            ) = this

            override fun putLong(
                key: String,
                value: Long,
            ) = this

            override fun putFloat(
                key: String,
                value: Float,
            ) = this

            override fun putBoolean(
                key: String,
                value: Boolean,
            ) = this

            override fun clear() = apply { values.keys.forEach { changes[it] = null } }

            override fun commit(): Boolean {
                if (failCommits) return false
                changes.forEach { (k, v) -> if (v == null) values.remove(k) else values[k] = v }
                return true
            }

            override fun apply() {
                commit()
            }
        }
}

class SpyLogger : LoggerProtocol {
    val entries = java.util.Collections.synchronizedList(mutableListOf<LogEntry>())

    override fun log(entry: LogEntry) {
        entries.add(entry)
    }

    fun dump(): String = synchronized(entries) { entries.joinToString("\n") { "${it.message} ${it.metadata}" } }
}
