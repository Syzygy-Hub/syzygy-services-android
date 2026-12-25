package com.syzygy.services.persistence

import android.content.Context
import android.content.SharedPreferences
import com.syzygyhub.foundation.contracts.storage.StorageKey
import com.syzygyhub.foundation.contracts.storage.StorageProvider
import com.syzygyhub.foundation.contracts.storage.SyzygyStorageError
import com.syzygyhub.foundation.errors.SyzygyErrorCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val PREFIX = "syzygy.kv."

/**
 * Persistent store for **non-sensitive** values, in its own SharedPreferences file.
 * Values are not encrypted; use [SecureStorageProvider] for secrets.
 *
 * [clear] removes only the entries written through this class.
 */
class SharedPreferencesStorageProvider internal constructor(
    private val preferences: () -> SharedPreferences,
) : StorageProvider {
    constructor(context: Context, name: String = "com.syzygy.services.storage") : this(
        lazyPreferences(context, name),
    )

    override suspend fun <T : Any> get(key: StorageKey<T>): T? =
        withContext(Dispatchers.IO) {
            val raw = preferences().getString(PREFIX + key.identifier, null)
            if (raw == null) key.defaultValue else key.decode(raw)
        }

    override suspend fun <T : Any> set(
        value: T,
        key: StorageKey<T>,
    ) = edit { putString(PREFIX + key.identifier, key.encode(value)) }

    override suspend fun <T : Any> remove(key: StorageKey<T>) = edit { remove(PREFIX + key.identifier) }

    override suspend fun clear() =
        edit {
            preferences().all.keys.filter { it.startsWith(PREFIX) }.forEach { remove(it) }
        }

    private suspend fun edit(change: SharedPreferences.Editor.() -> Unit) =
        withContext(Dispatchers.IO) { preferences().commitOrThrow(change) }
}

internal fun lazyPreferences(
    context: Context,
    name: String,
): () -> SharedPreferences {
    val appContext = context.applicationContext ?: context
    val preferences = lazy { appContext.getSharedPreferences(name, Context.MODE_PRIVATE) }
    return { preferences.value }
}

internal fun SharedPreferences.commitOrThrow(change: SharedPreferences.Editor.() -> Unit) {
    val editor = edit()
    editor.change()
    if (!editor.commit()) throw SyzygyStorageError(SyzygyErrorCode.unknown, "Could not write to storage")
}
