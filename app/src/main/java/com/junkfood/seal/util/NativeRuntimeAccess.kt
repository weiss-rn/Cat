package com.junkfood.seal.util

import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** Share initialized native payloads between processes; never repair while a process uses them. */
internal class NativeRuntimeAccess(
    private val initialize: () -> Unit,
    private val ready: () -> Boolean,
) {
    private val lock = ReentrantReadWriteLock(true)

    fun ensureReady() {
        if (ready()) return
        lock.write {
            if (!ready()) initialize()
            check(ready()) { "Native runtime initialization did not complete" }
        }
    }

    /** The blocking process executes and releases the lease on the same worker thread. */
    fun <T> use(block: () -> T): T {
        while (true) {
            ensureReady()
            lock.readLock().lock()
            try {
                if (ready()) return block()
            } finally {
                lock.readLock().unlock()
            }
        }
    }

    /** Read-only diagnostics can report a failed initialization without pretending it succeeded. */
    fun <T> inspect(block: () -> T): T = lock.read(block)

    /** Fail promptly rather than hold a UI action waiting behind a long download. */
    fun <T> maintain(block: () -> T): T {
        check(lock.writeLock().tryLock()) {
            "Native tools are in use; pause downloads before repair"
        }
        try {
            return block()
        } finally {
            lock.writeLock().unlock()
        }
    }
}
