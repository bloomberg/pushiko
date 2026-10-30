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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets.US_ASCII
import java.util.concurrent.ConcurrentHashMap

internal enum class ConnectProxyMode { TUNNEL, REJECT, STALL }

/** A loopback-only proxy that tunnels exclusively to the supplied local test server. */
internal class ConnectProxyFixture(
    private val target: InetSocketAddress,
    private val mode: ConnectProxyMode = ConnectProxyMode.TUNNEL,
    bindAddress: InetAddress = InetAddress.getLoopbackAddress()
) {
    private val listener = ServerSocket(0, 16, bindAddress)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    val requests = Channel<String>(Channel.UNLIMITED)
    val disconnected = Channel<Unit>(Channel.UNLIMITED)
    val address = listener.localSocketAddress as InetSocketAddress
    private val acceptJob = scope.launch {
        try {
            while (!listener.isClosed) {
                val client = listener.accept()
                sockets.add(client)
                scope.launch { serve(client) }
            }
        } catch (exception: IOException) {
            check(listener.isClosed) { "Proxy accept failed: $exception" }
        }
    }

    suspend fun close() {
        listener.close()
        // Wait for accept to stop before closing sockets so that none can escape the snapshot.
        acceptJob.join()
        sockets.forEach(Socket::close)
        scope.coroutineContext.job.cancelAndJoin()
    }

    private suspend fun serve(client: Socket) {
        try {
            val request = readHeaders(client)
            requests.send(request.substringBefore("\r\n"))
            when (mode) {
                ConnectProxyMode.TUNNEL -> tunnel(client)
                ConnectProxyMode.REJECT -> client.getOutputStream().apply {
                    write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n".toByteArray(US_ASCII))
                    flush()
                }
                ConnectProxyMode.STALL -> while (client.getInputStream().read() != -1) {
                    // Wait for the client to close its pending CONNECT request.
                }
            }
        } catch (_: IOException) {
            // Closing a tunnel or cancelling the client interrupts its blocking socket operations.
        } finally {
            client.close()
            sockets.remove(client)
            disconnected.trySend(Unit)
        }
    }

    private fun readHeaders(client: Socket): String {
        val bytes = ByteArrayOutputStream()
        var tail = 0
        while (bytes.size() < MAX_CONNECT_HEADERS) {
            val next = client.getInputStream().read()
            if (next == -1) {
                throw EOFException("CONNECT headers were truncated")
            }
            bytes.write(next)
            tail = tail shl 8 or next
            if (tail == END_OF_HEADERS) {
                return bytes.toString(US_ASCII)
            }
        }
        error("CONNECT headers exceeded the fixture limit")
    }

    private suspend fun tunnel(client: Socket) {
        Socket().use { upstream ->
            sockets.add(upstream)
            try {
                upstream.connect(target, UPSTREAM_CONNECT_TIMEOUT_MILLIS)
                client.getOutputStream().apply {
                    write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(US_ASCII))
                    flush()
                }
                coroutineScope {
                    launch { relay(client, upstream) }
                    launch { relay(upstream, client) }
                }
            } finally {
                sockets.remove(upstream)
            }
        }
    }

    private fun relay(source: Socket, destination: Socket) {
        try {
            source.getInputStream().copyTo(destination.getOutputStream())
        } catch (_: IOException) {
            // The opposite relay closes both sockets when either side reaches EOF.
        } finally {
            source.close()
            destination.close()
        }
    }
}

private const val MAX_CONNECT_HEADERS = 8_192
private const val END_OF_HEADERS = 0x0d0a0d0a
private const val UPSTREAM_CONNECT_TIMEOUT_MILLIS = 2_000
