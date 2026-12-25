package com.displayswarm.client

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList

/** Keeping, ending and bringing back a connection. */
class ConnectionTest {
    private fun touch(action: Int) = Wire.Message.Touch(action, 0, listOf(Wire.TouchPoint(0, 0f, 0f, 1f))).encode()
    private fun key(action: Int) = Wire.Message.Key(action, 29, 30, 0, "").encode()

    @Test fun aFullQueueDropsMovementButNeverARelease() = runBlocking {
        val q = SendQueue(limit = 4, hardLimit = 6)
        val down = touch(Wire.ACTION_DOWN)
        val up = touch(Wire.ACTION_UP)
        val keyUp = key(Wire.ACTION_UP)
        assertTrue(q.offer(down))
        repeat(10) { assertTrue(q.offer(touch(Wire.ACTION_MOVE))) }
        assertTrue(q.offer(up))
        assertTrue(q.offer(keyUp))
        val lastMove = touch(Wire.ACTION_MOVE)
        assertTrue(q.offer(lastMove))
        assertEquals(listOf(down, up, keyUp, lastMove), List(4) { q.next() })
        // Nothing left to give up: movement is refused, the rest gets in up to the hard limit.
        repeat(4) { assertTrue(q.offer(keyUp)) }
        assertFalse(q.offer(lastMove))
        repeat(2) { assertTrue(q.offer(keyUp)) }
        assertFalse(q.offer(keyUp))
        q.close()
        assertFalse(q.offer(keyUp))
        repeat(6) { assertEquals(keyUp, q.next()) }
        assertNull(q.next())
    }

    @Test fun retriesGoOnForMinutesAndThenEnd() {
        val waits = (0..1000).map { reconnectDelayMs(it) }.takeWhile { it != null }.filterNotNull()
        assertEquals(3_000L, waits.first())
        assertEquals(waits.sorted(), waits)
        assertTrue(waits.sum() in 10 * 60_000L..20 * 60_000L)
    }

    @Test fun aRetryFindsThePcAtItsNewAddress() {
        val fp = "ab".repeat(32)
        val saved = listOf(KnownHost("Desk", "10.0.0.9", 9999, fp, "00"))
        val byId = HostEntry("Desk", "10.0.0.5", 9999, idPrefix = fp.take(16))
        assertEquals("10.0.0.9", latestAddress(byId, saved).address)
        val unknown = HostEntry("Other", "10.0.0.5", 9999)
        assertEquals(unknown, latestAddress(unknown, saved))
    }

    private fun client(port: Int, statuses: MutableList<String>) = NetworkClient(
        "127.0.0.1", port,
        Wire.Hello(1080, 1920, 60_000, 400, 1, 0, 10, "d", "n", "t"),
        { _, _, _ -> }, { statuses += it }, {}, security = NetSecurity("d", "n")
    )

    @Test fun stoppingWhileTheConnectionIsBeingSecuredClosesIt() {
        ServerSocket(0).use { server ->
            val statuses = CopyOnWriteArrayList<String>()
            val c = client(server.localPort, statuses)
            c.start()
            server.accept().use { s ->
                s.soTimeout = 3_000
                val buf = ByteArray(4096)
                assertTrue("the TLS hello", s.getInputStream().read(buf) > 0)
                c.stop()
                val closed = try {
                    while (s.getInputStream().read(buf) >= 0) { }
                    true
                } catch (_: SocketTimeoutException) {
                    false
                } catch (_: java.io.IOException) {
                    true
                }
                assertTrue("still open", closed)
            }
            Thread.sleep(200)
            assertEquals("Disconnected", statuses.last())
            assertFalse("the user ended it", c.retryable)
        }
    }

    @Test fun aRefusedConnectionMayBeRetried() {
        val port = ServerSocket(0).use { it.localPort }
        val statuses = CopyOnWriteArrayList<String>()
        val c = client(port, statuses)
        c.start()
        val end = System.nanoTime() + 5_000_000_000
        while (statuses.none { it.startsWith("Disconnected") } && System.nanoTime() < end) Thread.sleep(10)
        assertTrue(statuses.last().startsWith("Disconnected"))
        assertTrue(c.retryable)
    }
}
