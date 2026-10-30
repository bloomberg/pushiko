/*
 * Copyright 2025 Bloomberg Finance L.P.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.bloomberg.pushiko.http

import com.bloomberg.pushiko.commons.slf4j.Logger
import com.bloomberg.pushiko.http.HttpClientProperties.Companion.OptionalHttpProperties
import com.bloomberg.pushiko.http.netty.EventLoopGroups.sharedEventLoopGroup
import com.bloomberg.pushiko.http.netty.EventLoopGroups.sharedSingleEventLoopGroup
import com.bloomberg.pushiko.http.netty.http2.newHttp2SslContext
import com.bloomberg.pushiko.proxies.SystemProxyHttpProperties
import io.netty.handler.ssl.OpenSsl
import io.netty.handler.ssl.SslContext
import io.netty.handler.ssl.SslProvider
import org.slf4j.LoggerFactory
import java.net.InetSocketAddress
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import javax.annotation.concurrent.NotThreadSafe
import javax.net.ssl.KeyManagerFactory
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract

@OptIn(ExperimentalContracts::class)
public fun HttpClient(block: HttpClientBuilder.() -> Unit): HttpClient {
    contract {
        callsInPlace(block, InvocationKind.EXACTLY_ONCE)
    }
    return HttpClientBuilder().apply(block).build()
}

private val httpLogger = LoggerFactory.getLogger(HttpClient::class.java)

public enum class EventLoopGroupType {
    PRIMARY,
    SECONDARY
}

@NotThreadSafe
public class HttpClientBuilder internal constructor() {
    public lateinit var host: CharSequence
    public var port: Int = 443
    public var requiresAlpn: Boolean = true
    public var httpProperties: HttpClientProperties? = null
    /**
     * Consults the JVM proxy selector for each new connection. An explicit proxy address in [httpProperties]
     * takes precedence. Disabled by default for the HTTP client; enabled by the APNs and FCM clients.
     */
    public var useSystemProxy: Boolean = false
    public var monitorConnectionHealth: Boolean = false
    public var eventLoopGroupType: EventLoopGroupType? = null

    private var privateKey: PrivateKey? = null
    private var privateKeyPassword: CharArray? = null
    private var clientCertificateChain: List<X509Certificate>? = null

    private var concurrentRequestWaterMark: ConcurrentRequestWaterMark = defaultWatermark

    private val sslContext: SslContext by lazy(LazyThreadSafetyMode.NONE) {
        newHttp2SslContext(
            sslProvider,
            clientCertificateChain?.let { keyManagerFactory() },
            requiresAlpn
        )
    }

    public fun clientCredentials(
        key: PrivateKey,
        keyPassword: CharArray,
        clientCertificate: X509Certificate
    ): HttpClientBuilder = clientCredentials(key, keyPassword, listOf(clientCertificate))

    /**
     * Configures the private key and complete X.509 certificate chain used for TLS client authentication.
     *
     * The chain must start with the client certificate and continue in issuer order.
     */
    public fun clientCredentials(
        key: PrivateKey,
        keyPassword: CharArray,
        clientCertificateChain: List<X509Certificate>
    ): HttpClientBuilder = apply {
        require(clientCertificateChain.isNotEmpty()) { "Client certificate chain must not be empty" }
        privateKey = key
        privateKeyPassword = keyPassword
        this.clientCertificateChain = clientCertificateChain.toList()
    }

    /**
     * Sets local concurrent-request watermarks for each connection. A peer-advertised HTTP/2 stream limit below
     * [high] is honoured, but a peer cannot raise concurrency above [high].
     */
    public fun concurrentRequestWatermark(low: Long, high: Long): HttpClientBuilder = apply {
        concurrentRequestWaterMark = ConcurrentRequestWaterMark(low, high)
    }

    @JvmSynthetic
    internal fun build() = HttpClient(
        InetSocketAddress.createUnresolved(host.toString(), port),
        sslContext,
        eventLoopGroupType?.eventLoopGroup() ?: sharedEventLoopGroup,
        (httpProperties ?: OptionalHttpProperties()).let {
            if (useSystemProxy) {
                SystemProxyHttpProperties(it, host.toString())
            } else {
                it
            }
        },
        concurrentRequestWaterMark,
        httpLogger
    )

    private fun EventLoopGroupType.eventLoopGroup() = when (this) {
        EventLoopGroupType.PRIMARY -> sharedEventLoopGroup
        EventLoopGroupType.SECONDARY -> sharedSingleEventLoopGroup
    }

    @JvmSynthetic
    internal fun keyManagerFactory() = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
        init(
            KeyStore.getInstance("PKCS12").apply {
                load(null)
                setKeyEntry("pushiko", privateKey, privateKeyPassword, clientCertificateChain!!.toTypedArray())
            },
            privateKeyPassword!!
        )
    }

    private companion object {
        private val logger = Logger()
        val sslProvider: SslProvider = if (OpenSsl.isAvailable()) {
            logger.info("Native SSL provider is available; will use native provider")
            SslProvider.OPENSSL
        } else {
            logger.info("Native SSL provider not available; will use JDK SSL provider")
            SslProvider.JDK
        }
    }
}
