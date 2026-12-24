package com.tiggy.bako.engine

import kotlinx.coroutines.flow.*

/**
 * Process-wide guard so only one heavy local engine runs at a time. Owners are compared by value:
 * callers rebuild owner strings such as "qwen:$id" for acquire and release.
 */
class LocalInferenceCoordinator {
    private val lock = Any()
    private val listeners = mutableMapOf<String, suspend () -> Unit>()
    private val _activeOwner = MutableStateFlow<String?>(null)
    val activeOwner: StateFlow<String?> = _activeOwner.asStateFlow()
    fun acquire(owner: String): Boolean = synchronized(lock) {
        if (_activeOwner.value != null) return false
        _activeOwner.value = owner
        true
    }
    fun release(owner: String) { synchronized(lock) { if (_activeOwner.value == owner) _activeOwner.value = null } }
    fun registerEvictor(owner: String, evict: suspend () -> Unit) { synchronized(listeners) { listeners[owner] = evict } }
    fun unregisterEvictor(owner: String) { synchronized(listeners) { listeners.remove(owner) } }
    suspend fun evictOthers(owner: String) {
        val modality = owner.substringBefore(':'); val callbacks = synchronized(listeners) { listeners.filterKeys { it.substringBefore(':') != modality }.values.toList() }; callbacks.forEach { it() }
    }
    fun isLocked(): Boolean = synchronized(lock) { _activeOwner.value != null }
    suspend fun <T> withInference(owner: String, block: suspend () -> T): T? {
        if (!acquire(owner)) return null
        return try {
            evictOthers(owner); block()
        } finally {
            release(owner)
        }
    }
    /**
     * Variant that briefly waits for an in-flight background/eviction task (up to [waitMs])
     * before returning null, preventing transient "本机另一项推理任务正在运行" errors when
     * switching tabs or immediately sending a message after cancellation/unloading.
     */
    suspend fun <T> withInferenceWaiting(owner: String, waitMs: Long = 1_500L, block: suspend () -> T): T? {
        val deadlineNs = System.nanoTime() + waitMs.coerceAtLeast(0L) * 1_000_000L
        while (!acquire(owner)) {
            if (System.nanoTime() >= deadlineNs) return null
            kotlinx.coroutines.delay(80L)
        }
        return try {
            evictOthers(owner); block()
        } finally {
            release(owner)
        }
    }
    companion object {
        /** Process-wide coordinator shared across ViewModels even across Activity recreations. */
        val shared: LocalInferenceCoordinator by lazy { LocalInferenceCoordinator() }
    }
}
