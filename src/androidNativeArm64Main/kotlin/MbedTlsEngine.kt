@file:OptIn(io.ktor.utils.io.InternalAPI::class)

package io.github.sealdice.mbedtls

import io.ktor.client.engine.*
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.http.cio.*
import io.ktor.http.content.OutgoingContent
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.*
import kotlinx.io.IOException
import kotlinx.coroutines.*

internal class MbedTlsEngine(override val config: MbedTlsConfig) : HttpClientEngineBase("ktor-mbedtls") {
    override val supportedCapabilities = setOf(HttpTimeoutCapability)

    override suspend fun execute(data: HttpRequestData): HttpResponseData {
        val url = data.url
        val secure = url.protocol == URLProtocol.HTTPS
        require(secure || url.protocol == URLProtocol.HTTP) { "Only HTTP and HTTPS are supported" }
        val proxy = config.proxy?.url
        require(proxy == null || proxy.protocol == URLProtocol.HTTP) { "Only HTTP proxies are supported" }
        val body = data.body.bytesForRequest()
        val head = data.requestHead(body.size, proxy.takeUnless { secure })
        val context = callContext()
        val scope = CoroutineScope(context)
        val start = GMTDate()
        val input = scope.writer(Dispatchers.IO) {
            val transport = Transport(data)
            try {
                transport.connect(proxy ?: url)
                if (secure) {
                    if (proxy != null) transport.tunnel(url, proxy)
                    transport.startTls(url, config.caBundlePath)
                }
                transport.write(head)
                transport.write(body)
                transport.copyTo(channel)
            } finally {
                transport.close()
            }
        }
        try {
            val response = input.channel.finalResponse()
            try {
                val status = HttpStatusCode.fromValue(response.status)
                val version = HttpProtocolVersion.parse(response.version)
                val headers = Headers.build {
                    val raw = response.headers
                    for (offset in raw.offsets()) {
                        append(raw.nameAtOffset(offset).toString(), raw.valueAtOffset(offset).toString())
                    }
                }
                val output = scope.writer {
                    try {
                        if (data.method != HttpMethod.Head && status.value != 204 && status.value != 304) {
                            val length = headers[HttpHeaders.ContentLength]?.toLong()
                            val encoding = headers[HttpHeaders.TransferEncoding]
                            if (length != null && encoding == null) {
                                if (length < 0 || input.channel.copyTo(channel, length) != length) {
                                    throw IOException("Response body does not match Content-Length")
                                }
                            } else {
                                parseHttpBody(version, -1, encoding, ConnectionOptions.Close, input.channel, channel)
                            }
                        }
                    } finally {
                        input.cancel()
                    }
                }
                return HttpResponseData(status, start, headers, version, output.channel, context)
            } finally {
                response.release()
            }
        } catch (cause: Throwable) {
            input.cancel()
            // Ktor wraps failures crossing the writer channel. Preserve the engine exception type.
            if (cause is ClosedByteChannelException) throw cause.cause ?: cause
            throw cause
        }
    }
}

private suspend fun ByteReadChannel.finalResponse(): Response {
    while (true) {
        val response = parseResponse(this) ?: throw IOException("Missing HTTP response")
        if (response.status !in 100..199) return response
        response.release()
        if (response.status == 101) throw IOException("HTTP protocol upgrade is unsupported")
    }
}

// Ktor plugins own redirects and authentication. Recalculate framing after materializing the body.
private fun HttpRequestData.requestHead(length: Int, proxy: Url?): ByteArray = buildString {
    val path = if (proxy == null) url.fullPath else "http://${url.hostWithPortIfSpecified}${url.fullPath}"
    append("${method.value} $path HTTP/1.1\r\n")
    append("Host: ${headers[HttpHeaders.Host] ?: url.hostWithPortIfSpecified}\r\n")
    append("Connection: close\r\nAccept-Encoding: identity\r\n")
    if (proxy != null) proxyAuthorization(proxy)?.let { append("Proxy-Authorization: $it\r\n") }
    mergeHeaders(headers, body) { name, value ->
        when (name.lowercase()) {
            "content-length", "transfer-encoding", "host", "connection", "accept-encoding", "proxy-authorization" -> Unit
            else -> append("$name: $value\r\n")
        }
    }
    if (length > 0 || method == HttpMethod.Post || method == HttpMethod.Put || method == HttpMethod.Patch) {
        append("Content-Length: $length\r\n")
    }
    append("\r\n")
}.encodeToByteArray()

private suspend fun OutgoingContent.bytesForRequest(): ByteArray = when (this) {
    is OutgoingContent.ByteArrayContent -> bytes()
    is OutgoingContent.NoContent -> ByteArray(0)
    is OutgoingContent.ReadChannelContent -> readFrom().toByteArray()
    is OutgoingContent.WriteChannelContent -> coroutineScope { writer { writeTo(channel) }.channel.toByteArray() }
    is OutgoingContent.ContentWrapper -> delegate().bytesForRequest()
    is OutgoingContent.ProtocolUpgrade -> throw IOException("HTTP protocol upgrade is unsupported")
}
