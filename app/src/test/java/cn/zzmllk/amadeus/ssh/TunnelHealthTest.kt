package cn.zzmllk.amadeus.ssh

import org.junit.Assert.*
import org.junit.Test
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class TunnelHealthTest {
    private fun probe(status: Int): Boolean = ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { server ->
        val worker = thread {
            server.accept().use { socket ->
                if (status == 0) Thread.sleep(400)
                else {
                    socket.soTimeout = 2_000
                    val reader = socket.getInputStream().bufferedReader()
                    while (!reader.readLine().isNullOrEmpty()) { }
                    socket.getOutputStream().write("HTTP/1.1 $status Test\r\nContent-Length: 0\r\nLocation: http://example.invalid/\r\nConnection: close\r\n\r\n".toByteArray())
                }
            }
        }
        try { tunnelHttpReady(server.localPort, if (status == 0) 150 else 2_000) } finally { worker.join(2_000) }
    }

    private fun status(portStatus: Int): Int? = ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { server ->
        val worker = thread {
            server.accept().use { socket ->
                socket.soTimeout = 2_000
                val reader = socket.getInputStream().bufferedReader()
                while (!reader.readLine().isNullOrEmpty()) { }
                socket.getOutputStream().write("HTTP/1.1 $portStatus Test\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            }
        }
        try { tunnelHttpStatus(server.localPort, "/management.html", 2_000) }
        finally { worker.join(2_000) }
    }

    @Test fun actualPageAndLoginChallengeAreReachable() {
        assertTrue(probe(200))
        assertTrue(probe(401))
        assertTrue(probe(302)) // Redirects are not followed beyond loopback.
    }

    @Test fun informationalResponsesAreNotTreatedAsReady() {
        assertFalse(probe(100))
    }

    @Test fun listeningWithoutAResponseIsNotAWorkingTunnel() {
        assertFalse(probe(0))
        assertFalse(probe(503))
        assertFalse(tunnelHttpReady(0))
    }

    @Test fun probeDrainsAResponseBodyBeforeClosingTheSocket() {
        val body = ByteArray(128 * 1024) { (it and 0x7f).toByte() }
        val drained = CountDownLatch(1)
        ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { server ->
            val worker = thread {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    while (!reader.readLine().isNullOrEmpty()) { }
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(body)
                        flush()
                    }
                    drained.countDown()
                }
            }
            try {
                assertEquals(200, tunnelHttpStatus(server.localPort, "/management.html", 2_000))
                assertTrue(drained.await(2, TimeUnit.SECONDS))
            } finally {
                server.close()
                worker.join(2_000)
            }
        }
    }

    @Test fun cpaPluginConsoleRequiresExactHttp200() {
        assertTrue(cpaConsoleResponseOk(status(200)))
        assertFalse(cpaConsoleResponseOk(status(302)))
        assertFalse(cpaConsoleResponseOk(status(401)))
        assertFalse(cpaConsoleResponseOk(status(503)))
        assertFalse(cpaConsoleResponseOk(null))
    }

    @Test fun cpaProbeAcceptsASlowValidFirstByteResponse() {
        val requestHeaders = java.util.concurrent.LinkedBlockingQueue<String>()
        val status = firstByteProbe(requestHeaders, "bytes 0-0/4051439", "x", delayMs = 1_700)
        assertTrue(requestHeaders.any { it == "Range: bytes=0-0" })
        assertEquals(206, status)
        assertTrue(cpaConsoleResponseOk(status, requestedFirstByte = true))
        assertFalse(cpaConsoleResponseOk(status))
    }

    @Test fun cpaProbeRejectsAnInvalidOrMissingPartialBody() {
        assertNull(firstByteProbe(java.util.concurrent.LinkedBlockingQueue(), "bytes 1-1/4051439", "x"))
        assertNull(firstByteProbe(java.util.concurrent.LinkedBlockingQueue(), "bytes 0-0/4051439", ""))
    }

    private fun firstByteProbe(
        requestHeaders: MutableCollection<String>,
        responseRange: String,
        body: String,
        delayMs: Long = 0
    ): Int? = ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { server ->
        val worker = thread {
            server.accept().use { socket ->
                socket.soTimeout = 2_000
                val reader = socket.getInputStream().bufferedReader()
                while (true) {
                    val line = reader.readLine()?.takeIf(String::isNotEmpty) ?: break
                    requestHeaders.add(line)
                }
                Thread.sleep(delayMs)
                val response = "HTTP/1.1 206 Partial Content\r\nContent-Range: $responseRange\r\n" +
                    "Content-Length: 1\r\nConnection: close\r\n\r\n$body"
                socket.getOutputStream().write(response.toByteArray())
            }
        }
        try {
            tunnelHttpStatus(server.localPort, "/management.html", 6_000, requestFirstByte = true)
        } finally {
            server.close()
            worker.join(2_000)
        }
    }

    @Test fun failuresKeepStageAndCauseWithoutLeakingConnectionValues() {
        val secret = "private-user@secret.example /private/key.pem"
        val auth = tunnelFailure(Exception("Auth fail $secret"), "SSH 身份验证与主机校验")
        assertTrue(auth.contains("身份验证失败"))
        assertFalse(auth.contains(secret))
        assertTrue(tunnelFailure(Exception(null, SocketTimeoutException(secret)), "检查已有通道").contains("SocketTimeoutException"))
        assertTrue(tunnelFailure(Exception(null as String?), "建立本地转发").contains("建立本地转发"))
        assertTrue(tunnelFailure(Exception("reject HostKey: $secret"), "SSH").contains("主机密钥校验失败"))
        assertTrue(tunnelFailure(java.net.BindException(secret), "建立本地转发").contains("本机端口被占用"))
    }
}
