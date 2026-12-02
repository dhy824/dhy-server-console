package cn.zzmllk.amadeus.ssh

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class LocalSshForwarderTest {
    @Test
    fun wildcardListenerAcceptsProfileLoopbackAndRejectsRoutableSources() {
        val listener = ServerSocket(0, 4, InetAddress.getByName("0.0.0.0"))
        val accepted = CountDownLatch(1)
        var loopbackSource = false
        val worker = thread {
            listener.accept().use { client ->
                loopbackSource = isLoopbackForwardSource(client.inetAddress)
                accepted.countDown()
            }
        }

        try {
            Socket().use { client ->
                client.connect(InetSocketAddress("127.0.0.2", listener.localPort), 2_000)
            }
            assertTrue(accepted.await(3, TimeUnit.SECONDS))
            worker.join(3_000)
            assertTrue(loopbackSource)
            assertTrue(isLoopbackForwardSource(InetAddress.getByName("127.0.0.17")))
            assertTrue(isLoopbackForwardSource(InetAddress.getByName("::1")))
            assertFalse(isLoopbackForwardSource(InetAddress.getByName("192.0.2.1")))
        } finally {
            listener.close()
            worker.join(3_000)
        }
    }
}
