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

package com.bloomberg.pushiko.proxies

import com.bloomberg.pushiko.http.IHttpClientProperties
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI

/**
 * Returns the first supported system proxy for [host], or null when a direct connection is preferred.
 * The result is a snapshot; long-lived clients must select again when opening replacement connections.
 */
public fun systemHttpsProxyAddress(host: String): InetSocketAddress? = URI("https", host, null, null).httpProxyAddress()

private fun URI.httpProxyAddress() = ProxySelector.getDefault()?.select(this)?.firstOrNull {
    Proxy.Type.HTTP === it.type() || Proxy.Type.DIRECT === it.type()
}?.let {
    it.address() as? InetSocketAddress
}

internal class SystemProxyHttpProperties(
    private val properties: IHttpClientProperties,
    private val host: String
) : IHttpClientProperties by properties {
    internal val hasExplicitProxy: Boolean
        get() = properties.unresolvedProxyAddress != null

    override val unresolvedProxyAddress: InetSocketAddress?
        get() = properties.unresolvedProxyAddress ?: systemHttpsProxyAddress(host)
}
