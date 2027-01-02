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

import com.bloomberg.pushiko.proxies.systemHttpsProxyAddress
import com.bloomberg.pushiko.proxies.SystemProxyHttpProperties
import com.bloomberg.pushiko.http.HttpClientProperties.Companion.OptionalHttpProperties
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@ResourceLock("JVM_PROXY_SELECTOR")
internal class ProxiesTest {
    private val previousSelector = ProxySelector.getDefault()
    private val previousProxyHost = System.getProperty("https.proxyHost")
    private val previousProxyPort = System.getProperty("https.proxyPort")
    @BeforeEach
    fun setUp() {
        System.setProperty("https.proxyHost", "localhost")
        System.setProperty("https.proxyPort", "8888")
    }

    @AfterEach
    fun tearDown() {
        ProxySelector.setDefault(previousSelector)
        restoreProperty("https.proxyHost", previousProxyHost)
        restoreProperty("https.proxyPort", previousProxyPort)
    }

    @Test
    fun nullSystemHttpsProxy() {
        System.clearProperty("https.proxyHost")
        System.clearProperty("https.proxyPort")
        assertNull(systemHttpsProxyAddress("api.push.apple.com"))
    }

    @Test
    fun productionSystemHttpsProxy() {
        systemHttpsProxyAddress("api.push.apple.com").apply {
            assertNotNull(this)
            assertEquals("localhost", hostName)
            assertEquals(8888, port)
        }
    }

    @Test
    fun sandboxSystemHttpsProxy() {
        systemHttpsProxyAddress("api.sandbox.push.apple.com").apply {
            assertNotNull(this)
            assertEquals("localhost", hostName)
            assertEquals(8888, port)
        }
    }

    @Test
    fun resolvedSystemHttpsProxyPreservesSelectorOrder() {
        val previous = ProxySelector.getDefault()
        val first = InetSocketAddress("127.0.0.1", 8888)
        val second = InetSocketAddress.createUnresolved("proxy.example", 9999)
        ProxySelector.setDefault(FixedProxySelector(listOf(
            Proxy(Proxy.Type.HTTP, first),
            Proxy(Proxy.Type.HTTP, second)
        )))
        try {
            systemHttpsProxyAddress("api.push.apple.com").apply {
                assertNotNull(this)
                assertFalse(isUnresolved)
                assertEquals(first, this)
            }
        } finally {
            ProxySelector.setDefault(previous)
        }
    }

    private class FixedProxySelector(private val proxies: List<Proxy>) : ProxySelector() {
        override fun select(uri: URI): List<Proxy> = proxies

        override fun connectFailed(uri: URI, socketAddress: SocketAddress, exception: IOException) = Unit
    }

    @Test
    fun systemProxyRefreshesAfterResolvedIpIsRetired() {
        val retiredAddress = InetSocketAddress("127.0.0.1", 8888)
        val replacementAddress = InetSocketAddress("127.0.0.2", 8888)
        val properties = SystemProxyHttpProperties(OptionalHttpProperties(), "api.push.apple.com")
        ProxySelector.setDefault(FixedProxySelector(listOf(Proxy(Proxy.Type.HTTP, retiredAddress))))
        assertEquals(retiredAddress, properties.unresolvedProxyAddress)

        ProxySelector.setDefault(FixedProxySelector(listOf(Proxy(Proxy.Type.HTTP, replacementAddress))))

        assertEquals(replacementAddress, properties.unresolvedProxyAddress)
    }

    @Test
    fun systemProxyCanSwitchToDirectConnections() {
        val properties = SystemProxyHttpProperties(OptionalHttpProperties(), "api.push.apple.com")
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 8888))
        ProxySelector.setDefault(FixedProxySelector(listOf(proxy)))
        assertNotNull(properties.unresolvedProxyAddress)

        ProxySelector.setDefault(FixedProxySelector(listOf(Proxy.NO_PROXY, proxy)))

        assertNull(properties.unresolvedProxyAddress)
    }

    @Test
    fun absentProxySelectorMeansDirectConnection() {
        ProxySelector.setDefault(null)

        assertNull(systemHttpsProxyAddress("api.push.apple.com"))
    }

    @Test
    fun explicitProxyOverridesSystemProxy() {
        val explicitAddress = InetSocketAddress.createUnresolved("explicit.example", 8888)
        val properties = SystemProxyHttpProperties(
            OptionalHttpProperties(unresolvedProxyAddress = explicitAddress), "api.push.apple.com"
        )

        assertEquals(explicitAddress, properties.unresolvedProxyAddress)
    }

    private fun restoreProperty(name: String, value: String?) {
        if (value == null) {
            System.clearProperty(name)
        } else {
            System.setProperty(name, value)
        }
    }
}
