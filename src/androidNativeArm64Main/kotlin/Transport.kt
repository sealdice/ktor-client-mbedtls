@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, io.ktor.utils.io.InternalAPI::class)

package io.github.sealdice.mbedtls

import io.github.sealdice.transport.*
import io.ktor.client.plugins.*
import io.ktor.client.request.HttpRequestData
import io.ktor.http.*
import io.ktor.utils.io.*
import kotlinx.io.IOException
import kotlinx.cinterop.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import platform.posix.F_OK
import platform.posix.access
import platform.posix.readlink
import kotlin.io.encoding.Base64
import kotlin.time.TimeSource

/** One connection per exchange. No native pointers escape the I/O coroutine. */
internal class Transport(private val request: HttpRequestData) {
    private val settings = request.getCapabilityOrNull(HttpTimeoutCapability)
    private val timeout = convertLongTimeoutToIntWithInfiniteAsZero(settings?.socketTimeoutMillis ?: 30_000L)
    private val handle = transport_create() ?: throw IOException("Cannot allocate HTTP transport")

    fun close() = transport_free(handle)

    private fun checkResult(result: Int) {
        if (result == TRANSPORT_TIMEOUT) throw SocketTimeoutException(request)
        if (result < 0) throw IOException(transport_error(handle)?.toKString() ?: "Transport error")
    }

    fun connect(url: Url) {
        val connectTimeout = convertLongTimeoutToIntWithInfiniteAsZero(settings?.connectTimeoutMillis ?: 30_000L)
        val host = url.host.removeSurrounding("[", "]")
        val result = transport_connect(handle, host, url.port.toString(), connectTimeout, timeout)
        if (result == TRANSPORT_TIMEOUT) throw ConnectTimeoutException(request)
        checkResult(result)
    }

    fun startTls(url: Url, caBundlePath: String?) {
        checkResult(transport_tls(handle, url.host.removeSurrounding("[", "]"), caBundlePath ?: localCaBundle()))
    }

    fun write(bytes: ByteArray) {
        if (bytes.isNotEmpty()) bytes.usePinned {
            checkResult(transport_write(handle, it.addressOf(0), bytes.size.convert()))
        }
    }

    private suspend fun read(bytes: ByteArray): Int {
        val start = TimeSource.Monotonic.markNow()
        while (true) {
            currentCoroutineContext().ensureActive()
            val remaining = if (timeout == 0) Long.MAX_VALUE else timeout - start.elapsedNow().inWholeMilliseconds
            if (remaining <= 0) throw SocketTimeoutException(request)
            val size = bytes.usePinned {
                transport_read(handle, it.addressOf(0), bytes.size.convert(), minOf(200L, remaining).toInt())
            }
            if (size != TRANSPORT_WAIT) {
                checkResult(size)
                return size
            }
        }
    }

    suspend fun copyTo(output: ByteWriteChannel) {
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val count = read(buffer)
            if (count == 0) return
            output.writeFully(buffer, 0, count)
            output.flush()
        }
    }

    suspend fun tunnel(target: Url, proxy: Url) {
        write(buildString {
            append("CONNECT ${target.hostWithPort} HTTP/1.1\r\nHost: ${target.hostWithPort}\r\n")
            proxyAuthorization(proxy)?.let { append("Proxy-Authorization: $it\r\n") }
            append("\r\n")
        }.encodeToByteArray())
        // No TLS bytes can arrive before we send the client hello.
        val reply = StringBuilder()
        val bytes = ByteArray(1024)
        while (!reply.endsWith("\r\n\r\n")) {
            val count = read(bytes)
            if (count == 0 || reply.length + count > 16 * 1024) throw IOException("Invalid proxy reply")
            reply.append(bytes.decodeToString(0, count))
        }
        val status = reply.toString().substringBefore("\r\n").split(' ').getOrNull(1)?.toIntOrNull()
        if (status == null || status !in 200..299) throw IOException("Proxy CONNECT failed ($status)")
    }
}

internal fun proxyAuthorization(proxy: Url): String? = proxy.user?.let {
    "Basic " + Base64.encode("$it:${proxy.password.orEmpty()}".encodeToByteArray())
}

// Preserve the standalone executable's optional adjacent cacert.pem override.
private fun localCaBundle(): String? = memScoped {
    val buffer = allocArray<ByteVar>(4096)
    val length = readlink("/proc/self/exe", buffer, 4096.convert()).toInt()
    if (length !in 1..4095) return@memScoped null
    val dir = buffer.readBytes(length).decodeToString().substringBeforeLast('/')
    "$dir/cacert.pem".takeIf { access(it, F_OK) == 0 }
}
