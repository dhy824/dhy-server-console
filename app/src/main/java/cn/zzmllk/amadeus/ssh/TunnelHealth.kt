package cn.zzmllk.amadeus.ssh

import java.net.InetSocketAddress
import java.net.Socket
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Locale
import cn.zzmllk.amadeus.data.IdentityKeyException

/** Probe fixed loopback HTTP services without Android proxy or cleartext-policy mediation. */
fun tunnelHttpReady(
    port: Int,
    path: String = "/",
    timeoutMillis: Int = 1_500,
    loopbackHost: String = "127.0.0.1"
): Boolean {
    return tunnelHttpStatus(port, path, timeoutMillis, loopbackHost)?.let { it in 200..499 } == true
}

fun tunnelHttpStatus(
    port: Int,
    path: String = "/",
    timeoutMillis: Int = 1_500,
    loopbackHost: String = "127.0.0.1",
    requestFirstByte: Boolean = false
): Int? {
    if (port !in 1024..65535) return null
    if (!loopbackHost.matches(Regex("^127\\.0\\.0\\.(?:[1-9]|1[0-7])$"))) return null
    if (!path.startsWith("/") || path.contains("..") || path.any { it.isISOControl() || it == '\\' }) return null
    var socket: Socket? = null
    return try {
        // Android's direct Socket constructor is more reliable for loopback probes than
        // constructing a Socket with Proxy.NO_PROXY; the latter can fail before the JSch
        // PortWatcher receives the connection on some Android network stacks.
        socket = Socket()
        socket.tcpNoDelay = true
        socket.soTimeout = timeoutMillis
        socket.connect(InetSocketAddress(loopbackHost, port), timeoutMillis)
        val rangeHeader = if (requestFirstByte) "Range: bytes=0-0\r\n" else ""
        val request = "GET $path HTTP/1.1\r\nHost: $loopbackHost\r\n${rangeHeader}Connection: close\r\n\r\n"
        socket.getOutputStream().apply {
            write(request.toByteArray(Charsets.US_ASCII))
            flush()
        }
        val input = BufferedInputStream(socket.getInputStream())
        val statusLine = readHttpLine(input)
        if (statusLine == null) {
            null
        } else {
            val status = statusLine.split(" ", limit = 3).getOrNull(1)?.toIntOrNull()
            if (status == null) {
                null
            } else {
                val headers = readHttpHeaders(input)
                if (requestFirstByte && status == 206) {
                    if (headers?.get("content-range")?.matches(FIRST_BYTE_CONTENT_RANGE) == true &&
                        headers["content-length"] == "1" && input.read() >= 0
                    ) status else null
                } else if (headers == null || status in 100..199 || status == 204 || status == 304) {
                    status
                } else {
                    // The probe used to stop after the status line. CPA's management page is
                    // several megabytes, so that left the remote HTTP connection writing into
                    // a channel that was immediately reset. Drain the declared body before
                    // closing the local socket so the next direct-tcpip channel can open cleanly.
                    drainHttpBody(input, headers)
                    status
                }
            }
        }
    } catch (_: Exception) {
        null
    } finally {
        try { socket?.close() } catch (_: Exception) { }
    }
}

private const val MAX_PROBE_BODY_BYTES = 8L * 1024L * 1024L
private val FIRST_BYTE_CONTENT_RANGE = Regex("bytes 0-0/[1-9][0-9]*")

private fun readHttpLine(input: InputStream): String? {
    val bytes = ByteArrayOutputStream()
    while (bytes.size() <= 32 * 1024) {
        val value = input.read()
        if (value < 0) return if (bytes.size() == 0) null else bytes.toString(Charsets.ISO_8859_1.name())
        if (value == '\n'.code) {
            val line = bytes.toByteArray()
            val length = if (line.lastOrNull() == '\r'.code.toByte()) line.size - 1 else line.size
            return String(line, 0, length, Charsets.ISO_8859_1)
        }
        bytes.write(value)
    }
    return null
}

private fun readHttpHeaders(input: InputStream): Map<String, String>? {
    val headers = linkedMapOf<String, String>()
    while (true) {
        val line = readHttpLine(input) ?: return null
        if (line.isEmpty()) return headers
        val separator = line.indexOf(':')
        if (separator <= 0) continue
        val name = line.substring(0, separator).trim().lowercase(Locale.ROOT)
        val value = line.substring(separator + 1).trim()
        headers[name] = if (headers[name].isNullOrEmpty()) value else headers.getValue(name) + "," + value
    }
}

private fun drainHttpBody(input: InputStream, headers: Map<String, String>) {
    val contentLength = headers["content-length"]?.toLongOrNull()
    val chunked = headers["transfer-encoding"]?.split(',')?.any { it.trim().equals("chunked", ignoreCase = true) } == true
    when {
        contentLength != null && contentLength >= 0L -> discardBytes(input, contentLength)
        chunked -> discardChunkedBody(input)
        else -> discardUntilEof(input)
    }
}

private fun discardBytes(input: InputStream, expected: Long) {
    require(expected <= MAX_PROBE_BODY_BYTES) { "HTTP probe response is too large" }
    val buffer = ByteArray(16 * 1024)
    var remaining = expected
    while (remaining > 0) {
        val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
        if (count < 0) return
        remaining -= count
    }
}

private fun discardChunkedBody(input: InputStream) {
    val buffer = ByteArray(16 * 1024)
    var total = 0L
    while (true) {
        val line = readHttpLine(input) ?: return
        val size = line.substringBefore(';').trim().toLongOrNull(16) ?: return
        if (size == 0L) {
            while (readHttpLine(input)?.isNotEmpty() == true) { }
            return
        }
        require(total + size <= MAX_PROBE_BODY_BYTES) { "HTTP probe response is too large" }
        var remaining = size
        while (remaining > 0) {
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (count < 0) return
            remaining -= count
            total += count
        }
        readHttpLine(input)
    }
}

private fun discardUntilEof(input: InputStream) {
    val buffer = ByteArray(16 * 1024)
    var total = 0L
    while (true) {
        val count = input.read(buffer)
        if (count < 0) return
        total += count
        require(total <= MAX_PROBE_BODY_BYTES) { "HTTP probe response is too large" }
    }
}

fun cpaConsoleResponseOk(status: Int?, requestedFirstByte: Boolean = false): Boolean =
    status == 200 || requestedFirstByte && status == 206

/** Backward-compatible overload for existing callers that pass only a timeout. */
fun tunnelHttpReady(port: Int, timeoutMillis: Int): Boolean = tunnelHttpReady(port, "/", timeoutMillis)

/** Error text never includes peer addresses, user names, key paths or raw library messages. */
fun tunnelFailure(error: Exception, phase: String): String {
    val chain = generateSequence<Throwable>(error) { it.cause }.take(8).toList()
    chain.filterIsInstance<IdentityKeyException>().firstOrNull()?.let { return "$phase：${it.message}" }
    val text = chain.joinToString(" ") { it.message.orEmpty() }.lowercase(Locale.ROOT)
    val detail = when {
        chain.any { it is java.net.BindException } || "address already in use" in text || "portforwardingl" in text -> "本机端口被占用，请检查设置中的本地端口。"
        "auth fail" in text || "authentication" in text -> "SSH 身份验证失败，请核对用户名及已导入的私钥。"
        "hostkey" in text || "host key" in text || "reject hostkey" in text -> "服务器主机密钥校验失败，请在设置中重新测试并核对指纹。"
        chain.any { it is java.net.SocketTimeoutException } || "timeout" in text || "timed out" in text -> "连接超时，请检查网络和服务器 SSH 连通性。"
        chain.any { it is java.net.UnknownHostException } -> "服务器地址解析失败，请检查地址和网络。"
        chain.any { it is java.net.ConnectException } -> "连接被拒绝或无法到达，请检查网络和服务器 SSH 状态。"
        else -> "请检查连接设置，或在设置中测试 SSH 连接。"
    }
    val type = chain.last().javaClass.simpleName.replace(Regex("[^A-Za-z0-9_]"), "").take(48).ifBlank { "Exception" }
    return "$phase：$detail（$type）"
}
