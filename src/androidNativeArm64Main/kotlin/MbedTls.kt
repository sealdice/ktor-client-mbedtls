package io.github.sealdice.mbedtls

import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.engines
import io.ktor.utils.io.InternalAPI

@OptIn(ExperimentalStdlibApi::class)
@Suppress("unused", "DEPRECATION")
@EagerInitialization
private val initHook = MbedTls

/** TLS always verifies the certificate chain and hostname. */
class MbedTlsConfig : HttpClientEngineConfig() {
    /** Optional PEM file. Otherwise use cacert.pem beside the executable, then the embedded roots. */
    var caBundlePath: String? = null
}

/** HTTP/1.1 engine for Kotlin/Native Android ARM64. */
@OptIn(InternalAPI::class)
data object MbedTls : HttpClientEngineFactory<MbedTlsConfig> {
    init {
        engines.append(this)
    }

    override fun create(block: MbedTlsConfig.() -> Unit): HttpClientEngine {
        val config = MbedTlsConfig().apply(block)
        return MbedTlsEngine(config)
    }
}
