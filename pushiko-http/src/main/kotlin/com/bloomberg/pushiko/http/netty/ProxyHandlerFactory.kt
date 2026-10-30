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

package com.bloomberg.pushiko.http.netty

import com.bloomberg.pushiko.commons.slf4j.Logger
import com.bloomberg.pushiko.netty.ktx.awaitKt
import io.netty.handler.proxy.HttpProxyHandler
import io.netty.resolver.AddressResolver
import io.netty.util.NetUtil
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.net.InetSocketAddress
import java.net.SocketAddress

internal sealed interface ProxyHandlerFactory {
    @Throws(IOException::class)
    suspend fun createProxyHandler(): HttpProxyHandler?
}

internal class HttpProxyHandlerFactory(
    private val resolver: AddressResolver<out SocketAddress>,
    private val refreshResolvedHostnames: Boolean = true,
    private val socketAddressProvider: suspend () -> InetSocketAddress?
) : ProxyHandlerFactory {
    private val logger = Logger()

    override suspend fun createProxyHandler(): HttpProxyHandler? {
        currentCoroutineContext().ensureActive()
        val socketAddress = socketAddressProvider() ?: return null
        val host = socketAddress.hostString
        val isIpLiteral = NetUtil.isValidIpV4Address(host) || NetUtil.isValidIpV6Address(host)
        // A resolved hostname is a DNS snapshot. Resolve it again for each replacement connection; hostString
        // preserves that hostname without performing the reverse lookup that hostName can trigger.
        val address = if (refreshResolvedHostnames && !socketAddress.isUnresolved && !isIpLiteral) {
            InetSocketAddress.createUnresolved(host, socketAddress.port)
        } else {
            socketAddress
        }
        val resolvedAddress = if (address.isUnresolved) {
            resolver.resolve(address).awaitKt()
        } else {
            address
        }
        logger.info("Using proxy address {}", resolvedAddress)
        return HttpProxyHandler(resolvedAddress)
    }
}
