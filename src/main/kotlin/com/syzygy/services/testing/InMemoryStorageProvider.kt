package com.syzygy.services.testing

import com.syzygyhub.foundation.contracts.storage.StorageKey
import com.syzygyhub.foundation.contracts.storage.StorageProvider
import java.util.concurrent.ConcurrentHashMap

/** Memory-only [StorageProvider] for tests. Nothing is persisted or encrypted. */
class InMemoryStorageProvider : StorageProvider {
    private val values = ConcurrentHashMap<String, String>()

    override suspend fun <T : Any> get(key: StorageKey<T>): T? =
        values[key.identifier]?.let(key::decode) ?: key.defaultValue

    override suspend fun <T : Any> set(
        value: T,
        key: StorageKey<T>,
    ) {
        values[key.identifier] = key.encode(value)
    }

    override suspend fun <T : Any> remove(key: StorageKey<T>) {
        values.remove(key.identifier)
    }

    override suspend fun clear() = values.clear()
}
