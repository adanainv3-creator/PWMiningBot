package com.rubidiumclient.utils

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

object CritLock {
    private val locked = AtomicBoolean(false)
    private val moduleLocks = ConcurrentHashMap<String, Mutex>()

    // Daha hızlı tryAcquire - spin lock
    fun tryAcquire(key: String): Boolean {
        var attempts = 0
        while (attempts < 50) { // 50 deneme
            if (locked.compareAndSet(false, true)) {
                return true
            }
            attempts++
            if (attempts % 10 == 0) {
                Thread.yield()
            }
        }
        return false
    }

    fun release(key: String) {
        locked.set(false)
    }

    suspend fun tryRunWait(key: String, timeoutMs: Long, block: suspend () -> Unit): Boolean {
        val lock = moduleLocks.computeIfAbsent(key) { Mutex() }
        val acquired = kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
            lock.lock()
            true
        } ?: false
        if (!acquired) return false
        try {
            block()
        } finally {
            lock.unlock()
        }
        return true
    }

    suspend fun tryRun(block: suspend () -> Unit) {
        if (!locked.compareAndSet(false, true)) return
        try {
            block()
        } finally {
            locked.set(false)
        }
    }
    
    suspend fun tryRun(moduleName: String, block: suspend () -> Unit) {
        val lock = moduleLocks.computeIfAbsent(moduleName) { Mutex() }
        if (!lock.tryLock()) return
        try {
            block()
        } finally {
            lock.unlock()
        }
    }
}