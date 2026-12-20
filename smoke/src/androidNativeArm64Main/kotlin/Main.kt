import io.github.sealdice.mbedtls.MbedTls
import io.ktor.client.*
import io.ktor.client.plugins.*
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.call.*
import io.ktor.client.engine.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.*
import kotlinx.coroutines.*

fun main(args: Array<String>) {
    when (args.first()) {
        "http" -> runBlocking {
            val base = args[1]
            val secure = args[2]
            val payload = """{"command":"测试","seq":123}"""
            HttpClient().use { client ->
                val result = client.post("$base/sign?seq=123") {
                    contentType(ContentType.Application.Json)
                    header(HttpHeaders.Authorization, "Bearer test-only")
                    setBody(payload)
                }
                check(result.status == HttpStatusCode.OK)
                check(result.headers["X-SET-TOKEN"] == "next")
                check(result.headers.getAll("X-Multi") == listOf("a", "b"))
                check(result.bodyAsText() == payload)
                check(client.post("$base/refresh").status == HttpStatusCode.NoContent)
                val binary = client.get("$base/redirect").body<ByteArray>()
                check(binary.contentEquals(ByteArray(131072) { it.toByte() }))
                check(client.head("$base/binary").contentLength() == binary.size.toLong())
                val uploads = listOf(
                    object : OutgoingContent.ReadChannelContent() {
                        override fun readFrom() = ByteReadChannel(binary)
                    },
                    object : OutgoingContent.WriteChannelContent() {
                        override suspend fun writeTo(channel: ByteWriteChannel) = channel.writeFully(binary)
                    },
                )
                for (upload in uploads) {
                    check(client.post("$base/upload") { setBody(upload) }.status == HttpStatusCode.NoContent)
                }
                coroutineScope {
                    List(6) { i -> async { check(client.get("$base/id/$i").bodyAsText() == "$i") } }.awaitAll()
                }
                check(client.get(secure).bodyAsText() == "secure")
                println("HTTP, JSON, headers, empty POST, redirect, binary, HEAD, uploads, concurrency, HTTPS OK")
            }
            HttpClient(MbedTls) {
                install(HttpTimeout)
            }.use { client ->
                val timeout = runCatching {
                    client.get("$base/stall") { timeout { socketTimeoutMillis = 300 } }
                }.exceptionOrNull()
                check(timeout is SocketTimeoutException) { "Unexpected timeout: $timeout" }
                val handshake = runCatching {
                    client.get(args[3]) { timeout { socketTimeoutMillis = 300 } }
                }.exceptionOrNull()
                check(handshake is SocketTimeoutException) { "Unexpected TLS handshake failure: $handshake" }
                check(runCatching { client.get("$base/truncated").bodyAsText() }.isFailure)
                println("TLS handshake timeout, read timeout and truncated response rejected")
            }
            val proxyUrl = base.replace("http://", "http://user:pass@")
            HttpClient { engine { proxy = ProxyBuilder.http(proxyUrl) } }.use { client ->
                check(client.get("http://example.invalid:8123/file?a=1").bodyAsText() == "proxied")
                check(client.get(secure).bodyAsText() == "secure")
                println("HTTP and HTTPS via authenticated HTTP proxy OK")
            }
        }
        "explicit" -> runBlocking {
            HttpClient(MbedTls) { engine { caBundlePath = args[2] } }.use { client ->
                check(client.get(args[1]).bodyAsText() == "secure")
                println("Explicit CA bundle OK")
            }
        }
        "untrusted" -> runBlocking {
            HttpClient().use { client ->
                val error = runCatching { client.get(args[1]) }.exceptionOrNull()
                check(error != null && error.toString().contains("certificate", ignoreCase = true)) { "$error" }
                println("Untrusted certificate rejected")
            }
        }
        else -> error("Expected http, explicit or untrusted")
    }
}
