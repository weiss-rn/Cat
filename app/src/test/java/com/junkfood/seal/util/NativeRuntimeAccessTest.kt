package com.junkfood.seal.util

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class NativeRuntimeAccessTest {
    @Test
    fun initializationIsRequiredAndIdempotent() {
        val ready = AtomicBoolean(false)
        val calls = AtomicInteger()
        val access =
            NativeRuntimeAccess(
                {
                    calls.incrementAndGet()
                    ready.set(true)
                },
                ready::get,
            )
        assertEquals("ok", access.use { "ok" })
        access.ensureReady()
        assertEquals(1, calls.get())
    }

    @Test
    fun failedInitializationDoesNotExposeReadiness() {
        var ready = false
        var failInitialization = true
        val access =
            NativeRuntimeAccess(
                {
                    if (failInitialization) error("missing library")
                    ready = true
                },
                { ready },
            )
        try {
            access.use { fail("Process must not run") }
            fail("Expected init failure")
        } catch (expected: IllegalStateException) {
            assertEquals("missing library", expected.message)
        }
        failInitialization = false
        assertEquals(7, access.use { 7 })
    }

    @Test
    fun repairIsRejectedWhileAProcessUsesPayloads() {
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val access = NativeRuntimeAccess({}, { true })
        val thread = Thread {
            access.use {
                entered.countDown()
                finish.await(5, TimeUnit.SECONDS)
            }
        }
        thread.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        try {
            access.maintain { fail("Repair must not race the process") }
            fail("Expected busy error")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("in use"))
        } finally {
            finish.countDown()
            thread.join(5000)
        }
        assertEquals("repair", access.maintain { "repair" })
    }

    @Test
    fun concurrentDownloadsShareReadOnlyPayloads() {
        val firstStarted = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val access = NativeRuntimeAccess({}, { true })
        val first = Thread {
            access.use {
                firstStarted.countDown()
                finish.await(5, TimeUnit.SECONDS)
            }
        }
        val second = Thread {
            access.use {
                secondStarted.countDown()
                finish.await(5, TimeUnit.SECONDS)
            }
        }
        first.start()
        assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
        second.start()
        try {
            assertTrue(secondStarted.await(5, TimeUnit.SECONDS))
        } finally {
            finish.countDown()
            first.join(5000)
            second.join(5000)
        }
    }

    @Test
    fun executionLeaseReleasesAfterFailure() {
        val access = NativeRuntimeAccess({}, { true })
        try {
            access.use { error("process failed") }
        } catch (_: IllegalStateException) {}
        assertEquals(1, access.maintain { 1 })
    }
}
