/*
 * Copyright 2026 Bloomberg Finance L.P.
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

import com.bloomberg.pushiko.http.HttpClientProperties.Companion.OptionalHttpProperties
import com.bloomberg.pushiko.http.netty.ChannelFactory
import com.bloomberg.pushiko.http.netty.HttpProxyHandlerFactory
import com.bloomberg.pushiko.http.netty.factoryConfiguration
import com.bloomberg.pushiko.netty.ktx.awaitKt
import com.bloomberg.pushiko.proxies.SystemProxyHttpProperties
import com.bloomberg.pushiko.server.FakeHttp2Server
import io.netty.channel.MultiThreadIoEventLoopGroup
import io.netty.channel.nio.NioIoHandler
import io.netty.handler.codec.http2.Http2SecurityUtil
import io.netty.handler.proxy.ProxyConnectException
import io.netty.handler.ssl.ApplicationProtocolConfig
import io.netty.handler.ssl.ApplicationProtocolConfig.Protocol.ALPN
import io.netty.handler.ssl.ApplicationProtocolConfig.SelectedListenerFailureBehavior.ACCEPT
import io.netty.handler.ssl.ApplicationProtocolConfig.SelectorFailureBehavior.NO_ADVERTISE
import io.netty.handler.ssl.ApplicationProtocolNames.HTTP_2
import io.netty.handler.ssl.SslContextBuilder
import io.netty.handler.ssl.SslProvider
import io.netty.handler.ssl.SupportedCipherSuiteFilter
import io.netty.pkitesting.CertificateBuilder
import io.netty.resolver.DefaultAddressResolverGroup
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.opentest4j.TestAbortedException
import java.io.IOException
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@ResourceLock("JVM_PROXY_SELECTOR")
@Timeout(value = 30L, unit = TimeUnit.SECONDS)
internal class HttpClientProxyTest {
    private val previousSelector = ProxySelector.getDefault()
    private val eventLoopGroup = MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory())
    private val certificate = CertificateBuilder().subject("CN=localhost").addSanDnsName("localhost")
        .setIsCertificateAuthority(true).buildSelfSigned()
    private val server = FakeHttp2Server(certificate = certificate)
    private val proxies = mutableListOf<ConnectProxyFixture>()
    private val sslContext = SslContextBuilder.forClient()
        .sslProvider(SslProvider.JDK)
        .ciphers(Http2SecurityUtil.CIPHERS, SupportedCipherSuiteFilter.INSTANCE)
        .trustManager(certificate.certificate)
        .applicationProtocolConfig(ApplicationProtocolConfig(ALPN, NO_ADVERTISE, ACCEPT, HTTP_2))
        .build()
    private val properties = OptionalHttpProperties().copy(
        connectionAcquisitionTimeout = 10L.seconds,
        connectionFuzzInterval = 0L.milliseconds,
        maximumConnectRetries = 0,
        maximumConnections = 1,
        maximumRequestRetries = 0,
        minimumConnections = 0
    )

    @AfterEach
    fun tearDown(): Unit = runBlocking {
        ProxySelector.setDefault(previousSelector)
        proxies.forEach { it.close() }
        server.close()
        eventLoopGroup.shutdownGracefully(0L, 0L, TimeUnit.MILLISECONDS).awaitKt()
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun sendsHttp2ThroughResolvedAndUnresolvedProxy(resolved: Boolean) = runBlocking {
        server.start()
        val proxy = newProxy()
        val address = if (resolved) {
            InetSocketAddress(
                InetAddress.getByAddress("selected-proxy.invalid", proxy.address.address.address), proxy.address.port
            )
        } else {
            InetSocketAddress.createUnresolved(proxy.address.address.hostAddress, proxy.address.port)
        }
        selectProxy(address)
        val client = HttpClient(
            server.clientAddress, sslContext, eventLoopGroup,
            SystemProxyHttpProperties(properties, "localhost")
        )
        try {
            withContext(Dispatchers.Default) {
                client.send(HttpRequest { authority("localhost"); path("/ok") }).use {
                    assertEquals(200, it.code)
                }
            }
            assertConnectRequest(proxy)
        } finally {
            client.close()
        }
    }

    @Test
    fun reconnectsAfterSystemProxyIpIsRetired() = runBlocking {
        server.start()
        val retiredProxy = newProxy()
        val replacementProxy = try {
            newProxy(bindAddress = InetAddress.getByName("::1"))
        } catch (exception: BindException) {
            throw TestAbortedException("IPv6 loopback is unavailable", exception)
        }
        selectProxy(retiredProxy.address)
        val factory = newChannelFactory()
        try {
            val original = withContext(Dispatchers.Default) { factory.make() }
            assertConnectRequest(retiredProxy)
            retiredProxy.close()
            withTimeout(5L.seconds) { original.closeFuture().awaitKt() }
            selectProxy(replacementProxy.address)

            val replacement = withContext(Dispatchers.Default) { factory.make() }

            assertTrue(replacement.isActive)
            assertConnectRequest(replacementProxy)
        } finally {
            factory.close()
        }
    }

    @Test
    fun rejectedConnectFailsWithoutHanging() = runBlocking {
        server.start()
        val proxy = newProxy(ConnectProxyMode.REJECT)
        selectProxy(proxy.address)
        val factory = newChannelFactory()
        try {
            val failure = withContext(Dispatchers.Default) {
                assertFailsWith<ProxyConnectException> { withTimeout(5L.seconds) { factory.make() } }
            }
            assertTrue(failure.message.orEmpty().contains("502"))
            withTimeout(5L.seconds) { proxy.disconnected.receive() }
        } finally {
            factory.close()
        }
    }

    @Test
    fun cancellingPendingConnectClosesTheProxySocket() = runBlocking {
        server.start()
        val proxy = newProxy(ConnectProxyMode.STALL)
        selectProxy(proxy.address)
        val factory = newChannelFactory()
        val creation = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { factory.make() }
        try {
            withTimeout(5L.seconds) { proxy.requests.receive() }

            creation.cancelAndJoin()

            withTimeout(5L.seconds) { proxy.disconnected.receive() }
            assertTrue(creation.isCancelled)
        } finally {
            creation.cancelAndJoin()
            factory.close()
        }
    }

    @Test
    fun stalledConnectTimesOutAndClosesTheProxySocket() = runBlocking {
        server.start()
        val proxy = newProxy(ConnectProxyMode.STALL)
        val resolver = DefaultAddressResolverGroup.INSTANCE.getResolver(eventLoopGroup.next())
        val handler = assertNotNull(HttpProxyHandlerFactory(resolver) { proxy.address }.createProxyHandler())
        handler.setConnectTimeoutMillis(100L)
        val channel = io.netty.bootstrap.Bootstrap()
            .group(eventLoopGroup)
            .channel(io.netty.channel.socket.nio.NioSocketChannel::class.java)
            .handler(handler)
            .connect(server.clientAddress)
            .channel()
        try {
            val failure = assertFailsWith<ProxyConnectException> {
                withTimeout(5L.seconds) { handler.connectFuture().awaitKt() }
            }
            assertTrue(failure.message.orEmpty().contains("timeout"))
            withTimeout(5L.seconds) { proxy.disconnected.receive() }
        } finally {
            channel.close().awaitKt()
        }
    }

    private fun newChannelFactory() = ChannelFactory(
        server.clientAddress, sslContext, eventLoopGroup,
        SystemProxyHttpProperties(properties, "localhost"), null, properties.factoryConfiguration()
    )

    private fun newProxy(
        mode: ConnectProxyMode = ConnectProxyMode.TUNNEL,
        bindAddress: InetAddress = InetAddress.getLoopbackAddress()
    ) = ConnectProxyFixture(server.clientAddress, mode, bindAddress).also { proxies.add(it) }

    private fun selectProxy(address: InetSocketAddress) {
        ProxySelector.setDefault(object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> = listOf(Proxy(Proxy.Type.HTTP, address))
            override fun connectFailed(uri: URI, socketAddress: SocketAddress, exception: IOException) {
                fail("Unexpected selector failure: $exception")
            }
        })
    }

    private suspend fun assertConnectRequest(proxy: ConnectProxyFixture) {
        assertEquals("CONNECT localhost:${server.port} HTTP/1.1", withTimeout(5L.seconds) { proxy.requests.receive() })
    }
}
