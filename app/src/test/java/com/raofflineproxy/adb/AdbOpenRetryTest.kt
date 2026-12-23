package com.raofflineproxy.adb

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbOpenRetryTest {

    private val calls = AtomicInteger()
    private val stuck = mutableListOf<Int>()
    private val interrupted = CountDownLatch(1)

    private fun waitForever(): Nothing {
        try {
            CountDownLatch(1).await()
            error("unreachable")
        } catch (e: InterruptedException) {
            interrupted.countDown()
            throw e
        }
    }

    @Test
    fun `returns the first answer`() {
        val result = retryWhileStuck(3, 5_000, stuck::add) { calls.incrementAndGet() }

        assertEquals(1, result)
        assertEquals(emptyList<Int>(), stuck)
    }

    @Test
    fun `interrupts an open that never returns and tries again`() {
        val result = retryWhileStuck(3, 200, stuck::add) {
            if (calls.incrementAndGet() == 1) waitForever()
            "open"
        }

        assertEquals("open", result)
        assertEquals(listOf(1), stuck)
        assertTrue(interrupted.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun `gives up when every attempt is stuck`() {
        assertThrows(IOException::class.java) {
            retryWhileStuck<String>(3, 100, stuck::add) { waitForever() }
        }
        assertEquals(listOf(1, 2, 3), stuck)
    }

    @Test
    fun `passes a refused open on without retrying`() {
        val error = assertThrows(IOException::class.java) {
            retryWhileStuck<String>(3, 5_000, stuck::add) {
                calls.incrementAndGet()
                throw IOException("rejected")
            }
        }

        assertEquals("rejected", error.message)
        assertEquals(1, calls.get())
    }
}
