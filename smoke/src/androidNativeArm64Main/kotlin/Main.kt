import io.github.sealdice.mbedtls.MbedTls
import io.ktor.client.*
import io.ktor.client.plugins.*
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.call.*
import io.ktor.client.engine.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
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
                check(client.get(secure).bodyAsText() == "secure")
                println("HTTP, JSON, headers, empty POST, redirect, binary, HTTPS OK")
            }
            HttpClient(MbedTls) {
                install(HttpTimeout)
            }.use { client ->
                val timeout = runCatching {
                    client.get("$base/stall") { timeout { socketTimeoutMillis = 300 } }
                }.exceptionOrNull()
                check(timeout is SocketTimeoutException) { "Unexpected timeout: $timeout" }
                check(runCatching { client.get("$base/truncated").bodyAsText() }.isFailure)
                println("Read timeout and truncated response rejected")
            }
            HttpClient { engine { proxy = ProxyBuilder.http(base) } }.use { client ->
                check(client.get(secure).bodyAsText() == "secure")
                println("HTTPS via HTTP proxy OK")
            }
        }
        "untrusted" -> runBlocking {
            HttpClient().use { client ->
                val error = runCatching { client.get(args[1]) }.exceptionOrNull()
                check(error != null && error.toString().contains("certificate", ignoreCase = true)) { "$error" }
                println("Untrusted certificate rejected")
            }
        }
        else -> error("Expected http or untrusted")
    }
}
