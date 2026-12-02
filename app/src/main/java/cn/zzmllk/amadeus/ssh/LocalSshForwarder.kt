package cn.zzmllk.amadeus.ssh

import com.jcraft.jsch.ChannelDirectTCPIP
import com.jcraft.jsch.Session
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/**
 * Android-local TCP listener backed by one SSH direct-tcpip channel per client.
 * This deliberately does not use JSch PortWatcher, whose listener lifecycle is
 * unreliable on some Android network stacks.
 */
internal fun isLoopbackForwardSource(address: InetAddress): Boolean = address.isLoopbackAddress

class LocalSshForwarder(
    private val session: Session,
    private val remoteHost: String,
    private val remotePort: Int,
    val localHost: String = "127.0.0.1"
) : AutoCloseable {
    private val threadId = AtomicInteger(0)
    private val workers = Executors.newCachedThreadPool(ThreadFactory { runnable ->
        Thread(runnable, "amadeus-zako-forward-${threadId.incrementAndGet()}").apply { isDaemon = true }
    })
    // Bind across loopback aliases because some Android stacks cannot route a profile alias
    // back to a socket bound only to that exact alias. Non-loopback clients are rejected below.
    private val listener = ServerSocket(0, 16, InetAddress.getByName("0.0.0.0"))
    @Volatile private var closed = false
    @Volatile var lastErrorType: String? = null

    val localPort: Int get() = listener.localPort

    init {
        workers.execute(::acceptLoop)
    }

    val isOpen: Boolean
        get() = !closed && !listener.isClosed && session.isConnected

    private fun acceptLoop() {
        try {
            while (!closed) {
                val client = listener.accept()
                if (isLoopbackForwardSource(client.inetAddress)) {
                    workers.execute { bridge(client) }
                } else {
                    try { client.close() } catch (_: Exception) { }
                }
            }
        } catch (_: Exception) {
            if (!closed) close()
        }
    }

    private fun bridge(client: Socket) {
        var channel: ChannelDirectTCPIP? = null
        var upstream: Future<*>? = null
        var downstream: Future<*>? = null
        try {
            client.tcpNoDelay = true
            channel = session.openChannel("direct-tcpip") as ChannelDirectTCPIP
            channel.setHost(remoteHost)
            channel.setPort(remotePort)
            channel.setOrgIPAddress(client.inetAddress.hostAddress ?: "127.0.0.1")
            channel.setOrgPort(client.port)
            val clientInput = client.getInputStream()
            val clientOutput = client.getOutputStream()
            // JSch requires both channel streams to be initialized before connect().
            // If connect() runs first, Android can receive a JSchException while the
            // desktop JVM may only log the ordering warning and continue.
            val channelInput = channel.inputStream
            val channelOutput = channel.outputStream
            channel.connect(10_000)
            upstream = workers.submit { copy(clientInput, channelOutput) }
            downstream = workers.submit { copy(channelInput, clientOutput) }
            while (!closed && !client.isClosed && !channel.isClosed && !upstream.isDone && !downstream.isDone) {
                Thread.sleep(100)
            }
        } catch (error: Exception) {
            lastErrorType = error.javaClass.simpleName.take(48)
        } finally {
            upstream?.cancel(true)
            downstream?.cancel(true)
            try { channel?.disconnect() } catch (_: Exception) { }
            try { client.close() } catch (_: Exception) { }
        }
    }

    private fun copy(input: java.io.InputStream, output: java.io.OutputStream) {
        val buffer = ByteArray(16 * 1024)
        while (!closed) {
            val count = input.read(buffer)
            if (count < 0) return
            output.write(buffer, 0, count)
            output.flush()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        try { listener.close() } catch (_: Exception) { }
        workers.shutdownNow()
    }
}
