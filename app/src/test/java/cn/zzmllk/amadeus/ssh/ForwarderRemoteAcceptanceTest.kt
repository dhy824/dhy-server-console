package cn.zzmllk.amadeus.ssh

import com.jcraft.jsch.JSch
import com.jcraft.jsch.Logger
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.Assert.assertTrue
import java.nio.file.Files
import java.nio.file.Paths
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ForwarderRemoteAcceptanceTest {
    @Test
    fun oneSessionServesSequentialAndConcurrentProfileAliasRequests() {
        val host = System.getenv("AMAD_DIAG_HOST")
        val username = System.getenv("AMAD_DIAG_USER")
        val keyPath = System.getenv("AMAD_DIAG_KEY")
        val knownHosts = System.getenv("AMAD_DIAG_KNOWN_HOSTS")
        assumeTrue(host != null && username != null && keyPath != null && knownHosts != null)
        val localHost = "127.0.0.2"
        val diagnosticLog: File? = System.getenv("AMAD_DIAG_LOG")?.let { File(it) }
        diagnosticLog?.delete()
        JSch.setLogger(object : Logger {
            override fun isEnabled(level: Int): Boolean = true
            override fun log(level: Int, message: String) {
                if (message.contains("channel", ignoreCase = true) || message.contains("open", ignoreCase = true)) {
                    diagnosticLog?.let { file ->
                        val safe = message.replace(Regex("\\d+\\.\\d+\\.\\d+\\.\\d+"), "<ip>")
                        FileOutputStream(file, true).use { stream -> stream.write("$level $safe\n".toByteArray()) }
                    }
                }
            }
        })
        val jsch = JSch().apply { setKnownHosts(requireNotNull(knownHosts)) }
        val key = Files.readAllBytes(Paths.get(requireNotNull(keyPath)))
        try {
            jsch.addIdentity("temporary-acceptance", key, null, null)
        } finally {
            key.fill(0)
        }
        val session = jsch.getSession(requireNotNull(username), requireNotNull(host), 22).apply {
            setConfig("StrictHostKeyChecking", "yes")
            setConfig("PreferredAuthentications", "publickey")
            setConfig("kex", "curve25519-sha256,curve25519-sha256@libssh.org,ecdh-sha2-nistp256,ecdh-sha2-nistp384,ecdh-sha2-nistp521,diffie-hellman-group-exchange-sha256,diffie-hellman-group16-sha512,diffie-hellman-group18-sha512,diffie-hellman-group14-sha256")
            setConfig("cipher.s2c", "aes128-gcm@openssh.com,aes256-gcm@openssh.com,aes128-ctr,aes192-ctr,aes256-ctr")
            setConfig("cipher.c2s", "aes128-gcm@openssh.com,aes256-gcm@openssh.com,aes128-ctr,aes192-ctr,aes256-ctr")
            serverAliveInterval = 15_000
            serverAliveCountMax = 3
            connect(15_000)
        }
        val forwarder = LocalSshForwarder(session, "127.0.0.1", 8317, localHost)
        val workers = Executors.newFixedThreadPool(6)
        try {
            val sequential = (1..8).map { index ->
                val startedAt = System.nanoTime()
                val status = tunnelHttpStatus(forwarder.localPort, "/management.html", 30_000, localHost)
                val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
                println("seq=$index elapsedMs=$elapsedMs status=$status isOpen=${forwarder.isOpen} session=${session.isConnected} bridgeError=${forwarder.lastErrorType} message=${forwarder.lastErrorMessage} stack=${forwarder.lastErrorStack}")
                status
            }
            assertTrue("sequential=$sequential bridgeError=${forwarder.lastErrorType} message=${forwarder.lastErrorMessage} stack=${forwarder.lastErrorStack}", sequential.all { it == 200 })
            // Use the lightweight CPA API endpoint for concurrency so page transfer time does not mask channel reuse.
            val requests = (1..6).map {
                workers.submit(Callable {
                    val startedAt = System.nanoTime()
                    val status = tunnelHttpStatus(forwarder.localPort, "/v1/models", 6_000, localHost)
                    val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
                    println("concurrent-request elapsedMs=$elapsedMs status=$status isOpen=${forwarder.isOpen} session=${session.isConnected} bridgeError=${forwarder.lastErrorType} message=${forwarder.lastErrorMessage}")
                    status
                })
            }
            val concurrent = requests.map { it.get(45, TimeUnit.SECONDS) }
            println("concurrent=$concurrent bridgeError=${forwarder.lastErrorType} message=${forwarder.lastErrorMessage} stack=${forwarder.lastErrorStack}")
            assertTrue("concurrent=$concurrent bridgeError=${forwarder.lastErrorType} message=${forwarder.lastErrorMessage} stack=${forwarder.lastErrorStack}", concurrent.all { it in 200..499 })
        } finally {
            workers.shutdownNow()
            forwarder.close()
            session.disconnect()
        }
    }
}
