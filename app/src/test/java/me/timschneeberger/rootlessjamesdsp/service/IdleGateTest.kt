package me.timschneeberger.rootlessjamesdsp.service

import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class IdleGateTest {
    @Test
    fun returnsAtOnceWhenTheConditionIsAlreadyFalse() {
        val gate = IdleGate(10_000)
        val began = System.nanoTime()
        gate.awaitWhile { false }
        assertTrue(System.nanoTime() - began < TimeUnit.MILLISECONDS.toNanos(100))
    }

    @Test
    fun wakesOnAPoke() {
        val gate = IdleGate(10_000)
        val waker = Thread {
            try { Thread.sleep(50) } catch (_: InterruptedException) {}
            gate.poke()
        }
        waker.start()
        gate.awaitWhile { true }
        waker.join()
    }

    @Test
    fun theTimeoutEndsTheWait() {
        val gate = IdleGate(100)
        val began = System.nanoTime()
        gate.awaitWhile { true }
        assertTrue(System.nanoTime() - began >= TimeUnit.MILLISECONDS.toNanos(90))
    }

    @Test
    fun anInterruptEndsTheWait() {
        val gate = IdleGate(10_000)
        Thread.currentThread().interrupt()
        assertThrows(InterruptedException::class.java) { gate.awaitWhile { true } }
        // Clear the flag so later tests are unaffected
        Thread.interrupted()
    }

    @Test
    fun aFlagFlippedAndPokedRightAfterTheCheckIsNotMissed() {
        val gate = IdleGate(5_000)
        for (round in 0 until 300) {
            val flag = java.util.concurrent.atomic.AtomicBoolean(true)
            val checked = CountDownLatch(1)
            val waiter = Thread {
                gate.awaitWhile { flag.get() }
                checked.countDown()
            }
            waiter.start()
            // Flip and poke immediately, without any synchronisation with the
            // waiter's check: this is the race the gate's lock must close.
            flag.set(false)
            gate.poke()
            assertTrue("round $round", checked.await(1, TimeUnit.SECONDS))
            waiter.join()
        }
    }

    @Test
    fun pokeWithoutAWaiterIsHarmless() {
        val gate = IdleGate(50)
        gate.poke()
        // awaitWhile comes back after one wake-up even while the condition still holds
        gate.awaitWhile { true }
    }
}
