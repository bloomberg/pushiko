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

@file:OptIn(ExperimentalCoroutinesApi::class)

package com.bloomberg.pushiko.http.netty

import io.netty.channel.MultiThreadIoEventLoopGroup
import io.netty.channel.nio.NioIoHandler
import io.netty.resolver.AddressResolver
import io.netty.resolver.dns.DefaultDnsServerAddressStreamProvider
import io.netty.resolver.dns.RoundRobinDnsAddressResolverGroup
import io.netty.util.concurrent.ImmediateEventExecutor
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.UnknownHostException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class HttpProxyHandlerFactoryTest {
    private val eventLoopGroup = MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory())
    private val resolverGroups = RoundRobinDnsAddressResolverGroup(
        eventLoopGroup.datagramChannelClass(),
        DefaultDnsServerAddressStreamProvider.INSTANCE
    )
    private val executor = ImmediateEventExecutor.INSTANCE

    @AfterEach
    fun tearDown() {
        resolverGroups.use {
            eventLoopGroup.shutdownGracefully().get()
        }
    }

    @Test
    fun createProxyHandlerFromUnresolvedAddress(): Unit = runTest {
        val factory = HttpProxyHandlerFactory(resolverGroups.getResolver(eventLoopGroup.next())) {
            InetSocketAddress.createUnresolved("localhost", 8888)
        }
        val address = assertNotNull(factory.createProxyHandler()).proxyAddress<InetSocketAddress>()
        assertFalse(address.isUnresolved)
        assertEquals("localhost", address.hostName)
        assertEquals(8888, address.port)
    }

    @Test
    fun resolvedIpLiteralsDoNotRequireDns(): Unit = runTest {
        val resolver = mock<AddressResolver<SocketAddress>>()
        listOf("127.0.0.1", "::1").forEach { literal ->
            val proxyAddress = InetSocketAddress(literal, 8888)
            val factory = HttpProxyHandlerFactory(resolver) { proxyAddress }
            val handler = assertNotNull(factory.createProxyHandler())
            assertEquals(proxyAddress, handler.proxyAddress())
        }
        verifyNoInteractions(resolver)
    }

    @Test
    fun replacementConnectionResolvesHostnameAfterOldIpIsRetired(): Unit = runTest {
        val retiredAddress = InetSocketAddress(
            InetAddress.getByAddress("proxy.example", byteArrayOf(127, 0, 0, 1)), 8888
        )
        val replacementAddress = InetSocketAddress("127.0.0.2", 8888)
        val unresolvedAddress = InetSocketAddress.createUnresolved("proxy.example", 8888)
        val resolver = mock<AddressResolver<SocketAddress>>()
        whenever(resolver.resolve(unresolvedAddress)).thenReturn(
            executor.newSucceededFuture(retiredAddress),
            executor.newSucceededFuture(replacementAddress)
        )
        val factory = HttpProxyHandlerFactory(resolver) { retiredAddress }

        val firstHandler = assertNotNull(factory.createProxyHandler())
        val replacementHandler = assertNotNull(factory.createProxyHandler())

        assertEquals(retiredAddress, firstHandler.proxyAddress())
        assertEquals(replacementAddress, replacementHandler.proxyAddress())
        assertNotSame(firstHandler, replacementHandler)
        verify(resolver, times(2)).resolve(unresolvedAddress)
    }

    @Test
    fun removedProxyDoesNotReusePreviousHandler(): Unit = runTest {
        val resolver = mock<AddressResolver<SocketAddress>>()
        var proxyAddress: InetSocketAddress? = InetSocketAddress("127.0.0.1", 8888)
        val factory = HttpProxyHandlerFactory(resolver) { proxyAddress }
        assertNotNull(factory.createProxyHandler())

        proxyAddress = null

        assertNull(factory.createProxyHandler())
        verifyNoInteractions(resolver)
    }

    @Test
    fun dnsFailureIsPropagated(): Unit = runTest {
        val resolver = mock<AddressResolver<SocketAddress>>()
        val failure = UnknownHostException("proxy.example")
        whenever(resolver.resolve(any())).thenReturn(executor.newFailedFuture(failure))
        val factory = HttpProxyHandlerFactory(resolver) { InetSocketAddress.createUnresolved("proxy.example", 8888) }

        assertSame(failure, assertFailsWith<UnknownHostException> { factory.createProxyHandler() })
    }

    @Test
    fun cancellationCancelsPendingDnsResolution(): Unit = runTest {
        val resolver = mock<AddressResolver<SocketAddress>>()
        val pendingResolution = executor.newPromise<SocketAddress>()
        whenever(resolver.resolve(any())).thenReturn(pendingResolution)
        val factory = HttpProxyHandlerFactory(resolver) { InetSocketAddress.createUnresolved("proxy.example", 8888) }
        val creation = async(start = CoroutineStart.UNDISPATCHED) { factory.createProxyHandler() }

        creation.cancelAndJoin()

        assertTrue(pendingResolution.isCancelled)
    }
}
