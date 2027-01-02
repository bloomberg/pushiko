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

@file:JvmName("ApnsClients")

package com.bloomberg.pushiko.apns

import com.bloomberg.pushiko.apns.annotations.ApnsMarker
import com.bloomberg.pushiko.apns.certificates.willExpireWithin
import com.bloomberg.pushiko.apns.exceptions.ApnsException
import com.bloomberg.pushiko.apns.keys.ApnsProviderToken
import com.bloomberg.pushiko.apns.keys.ApnsSigningKey
import com.bloomberg.pushiko.apns.keys.pkcs12PrivateKeyEntry
import com.bloomberg.pushiko.apns.keys.x509CertificateChain
import com.bloomberg.pushiko.api.metrics.Gauges
import com.bloomberg.pushiko.api.metrics.Metrics
import com.bloomberg.pushiko.commons.UNREACHABLE_KOTLIN_VERSION
import com.bloomberg.pushiko.commons.coroutines.CommonPoolDispatcher
import com.bloomberg.pushiko.commons.slf4j.Logger
import com.bloomberg.pushiko.api.exceptions.ClientClosedException
import com.bloomberg.pushiko.health.HealthCheck
import com.bloomberg.pushiko.http.EventLoopGroupType
import com.bloomberg.pushiko.http.HttpClient
import com.bloomberg.pushiko.http.HttpClientProperties
import com.bloomberg.pushiko.http.HttpRequest
import com.bloomberg.pushiko.http.HttpResponse
import com.bloomberg.pushiko.http.exceptions.HttpClientClosedException
import com.bloomberg.pushiko.proxies.systemHttpsProxyAddress
import kotlinx.coroutines.CancellationException
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.future
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection.HTTP_BAD_REQUEST
import java.net.HttpURLConnection.HTTP_CREATED
import java.net.HttpURLConnection.HTTP_INTERNAL_ERROR
import java.net.HttpURLConnection.HTTP_MULT_CHOICE
import java.net.HttpURLConnection.HTTP_OK
import java.net.InetSocketAddress
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.time.Clock
import java.util.Date
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.function.Consumer
import javax.annotation.concurrent.NotThreadSafe
import javax.annotation.concurrent.ThreadSafe
import kotlin.time.toKotlinDuration

private const val TOKEN_PATH_CAPACITY = 128
private const val UPPERCASE_HEX_DIGITS = "0123456789ABCDEF"

private fun Int.isUriUnreservedByte() =
    this in 'a'.code..'z'.code ||
        this in 'A'.code..'Z'.code ||
        this in '0'.code..'9'.code ||
        this == '-'.code ||
        this == '.'.code ||
        this == '_'.code ||
        this == '~'.code

private fun String.deviceTokenPath() = buildString(TOKEN_PATH_CAPACITY) {
    append("/3/device/")
    val encodeDots = this@deviceTokenPath == "." || this@deviceTokenPath == ".."
    this@deviceTokenPath.toByteArray(Charsets.UTF_8).forEach { byte ->
        val value = byte.toInt() and 0xFF
        if (!encodeDots && value.isUriUnreservedByte()) {
            append(value.toChar())
        } else {
            append('%')
            append(UPPERCASE_HEX_DIGITS[value ushr 4])
            append(UPPERCASE_HEX_DIGITS[value and 0x0F])
        }
    }
}
private const val POST = "POST"
private const val APNS_COLLAPSE_ID_HEADER = "apns-collapse-id"
private const val APNS_EXPIRATION_HEADER = "apns-expiration"
private const val APNS_ID_HEADER = "apns-id"
private const val APNS_PRIORITY_HEADER = "apns-priority"
private const val APNS_PUSH_TYPE_HEADER = "apns-push-type"
private const val APNS_TOPIC_HEADER = "apns-topic"
private const val APNS_UNIQUE_ID_HEADER = "apns-unique-id"
private const val AUTHORIZATION_HEADER = "authorization"
private const val EXPIRED_PROVIDER_TOKEN_REASON = "ExpiredProviderToken"

// Empirically the Apple Push Notification service peer allows up to 1000 concurrent requests per connection.
private const val DEFAULT_REQUESTS_WATER_MARK_LOW = 500L
private const val DEFAULT_REQUESTS_WATER_MARK_HIGH = 1200L

private fun ApnsEnvironment.maxConnectionAge() = when (this) {
    ApnsEnvironment.PRODUCTION -> Duration.INFINITE
    ApnsEnvironment.DEVELOPMENT -> 10L.minutes
}

/**
 * Constructs a fully configured [ApnsClient] instance.
 *
 * @param block for configuring the client.
 *
 * @return client instance configured using the received lambda.
 *
 * @sample com.bloomberg.pushiko.apns.cli.createClient
 */
@OptIn(ExperimentalContracts::class)
@ApnsMarker
@JvmSynthetic
public fun ApnsClient(block: ApnsClient.Builder.() -> Unit): ApnsClient {
    contract {
        callsInPlace(block, InvocationKind.EXACTLY_ONCE)
    }
    return ApnsClient.Builder().apply(block).build()
}

@Suppress("NEWER_VERSION_IN_SINCE_KOTLIN")
@SinceKotlin(UNREACHABLE_KOTLIN_VERSION)
public fun ApnsClient(consumer: Consumer<ApnsClient.Builder>): ApnsClient = ApnsClient(consumer::accept)

private fun ApnsEnvironment.eventLoopGroupType() = when (this) {
    ApnsEnvironment.PRODUCTION -> EventLoopGroupType.PRIMARY
    ApnsEnvironment.DEVELOPMENT -> EventLoopGroupType.SECONDARY
}

/**
 * A client for sending push notification messages to Apple Push Notifications service (APNs).
 *
 * Clients internally use an HTTP connection pool for connecting to APNs. They are inherently thread-safe and
 * normally intended to live until the JVM begins shutting down. Clients gracefully close in an orderly manner,
 * releasing their connections resources. Once closed, clients can no longer be used to send any notification
 * requests.
 *
 * @since 0.12.0
 */
@ThreadSafe
public class ApnsClient private constructor(
    private val httpClient: HttpClient,
    javaDispatcher: CoroutineDispatcher? = null,
    private val providerToken: ApnsProviderToken? = null
) {
    private val logger = Logger()
    private val lifecycleJob = SupervisorJob()
    private val operationJob = SupervisorJob(lifecycleJob)
    private val javaScope = CoroutineScope(operationJob + (javaDispatcher ?: CommonPoolDispatcher))
    private val closeJob = CoroutineScope(javaScope.coroutineContext + lifecycleJob).async(start = CoroutineStart.LAZY) {
        try {
            operationJob.cancelAndJoin()
            httpClient.close()
        } finally {
            lifecycleJob.complete()
        }
    }

    /**
     * @since 0.24.0
     */
    @JvmField
    public val healthComponent: HealthComponent = HealthComponent()

    @JvmField
    public val metricsComponent: MetricsComponent = MetricsComponent()

    /**
     * Suspends the current coroutine until this [ApnsClient] has been allowed to complete all of its initial
     * preparation such as pre-populating its internal HTTP connection pool.
     *
     * @throws CancellationException if the job of the coroutine context is cancelled or completed.
     *
     * @since 0.19.0
     */
    @JvmSynthetic
    public suspend fun joinStart(): Unit = withOperationContext {
        providerToken?.currentAuthorization()
        httpClient.prepare()
    }

    /**
     * @see [joinStart]
     *
     * @since 0.22.0
     */
    @Suppress("NEWER_VERSION_IN_SINCE_KOTLIN")
    @SinceKotlin(UNREACHABLE_KOTLIN_VERSION)
    public fun joinStartFuture(): CompletableFuture<Unit> = javaScope.future(start = CoroutineStart.UNDISPATCHED) {
        joinStart()
    }

    /**
     * Sends a push notification request to Apple Push Notification service (APNs).
     *
     * Even if this attempt is completed successfully, the onward delivery of the notification from APNs to the
     * intended receiver (such as an iOS app) is not necessarily immediate and is not guaranteed to succeed.
     *
     * Requests that meet with a client error response should not be retried (with the possible exception of a 429
     * response). Unregistered or invalid device tokens as cited in error responses should not be re-used.
     *
     * Even if the request has failed with an exception the notification might still make it to the intended receiver.
     * Callers might retry failed requests after a suggested time period, once the underlying issue is resolved.
     *
     * @param request to send to APNs.
     *
     * @return the parsed response received from APNs.
     *
     * @throws ClientClosedException if the client is closed.
     * @throws CancellationException if the job of the coroutine context is cancelled or completed.
     * @throws java.io.IOException
     *
     * @since 0.12.0
     */
    @JvmSynthetic
    public suspend fun send(
        request: ApnsRequest
    ): ApnsResponse = withOperationContext {
        runCatching {
            val authorization = providerToken?.currentAuthorization()
            doSend(HttpRequest {
                method(POST)
                path(request.deviceToken.deviceTokenPath())
                authorization?.let { header(AUTHORIZATION_HEADER, it) }
                request.headers.run {
                    collapseId?.let { header(APNS_COLLAPSE_ID_HEADER, it) }
                    expiration?.let { header(APNS_EXPIRATION_HEADER, it.epochSecond) }
                    id?.let { header(APNS_ID_HEADER, it.toString()) }
                    priority?.let { header(APNS_PRIORITY_HEADER, it.code) }
                    pushType?.let { header(APNS_PUSH_TYPE_HEADER, it.value) }
                    header(APNS_TOPIC_HEADER, topic)
                }
                wantsResponseBody = false
                body(request.payload)
            }, authorization)
        }.getOrElse {
            throw if (it is HttpClientClosedException) {
                ClientClosedException
            } else {
                it
            }
        }
    }

    /**
     * Sends a push notification request to Apple Push Notification service (APNs).
     *
     * @param request to send to APNs.
     *
     * @return future which is complete once a response has been received from the peer or an exception has been
     *   raised.
     *
     * @see [send]
     *
     * @since 0.22.0
     */
    @Suppress("NEWER_VERSION_IN_SINCE_KOTLIN")
    @SinceKotlin(UNREACHABLE_KOTLIN_VERSION)
    public fun sendFuture(request: ApnsRequest): CompletableFuture<ApnsResponse> = javaScope.future(
        start = CoroutineStart.UNDISPATCHED
    ) {
        send(request)
    }

    /**
     * Cancels and waits for startup and send operations, then closes HTTP resources.
     * Once closing begins, this client can no longer be used to send notification requests.
     * Cancelling this call only stops the caller waiting; shutdown continues. Repeated calls await the same result.
     *
     * @throws CancellationException if the job of the coroutine context is cancelled or completed.
     *
     * @since 0.12.0
     */
    @JvmSynthetic
    public suspend fun close() {
        startClose()
        closeJob.await()
    }

    /**
     * @see [close]
     *
     * Cancelling the returned future only stops waiting; shutdown continues.
     *
     * @since 0.22.0
     */
    @Suppress("NEWER_VERSION_IN_SINCE_KOTLIN")
    @SinceKotlin(UNREACHABLE_KOTLIN_VERSION)
    public fun closeFuture(): CompletableFuture<Unit> {
        startClose()
        return CompletableFuture<Unit>().also { future ->
            closeJob.invokeOnCompletion { failure ->
                if (failure == null) {
                    future.complete(Unit)
                } else {
                    future.completeExceptionally(failure)
                }
            }
        }
    }

    private fun startClose() {
        operationJob.cancel()
        closeJob.start()
    }

    private suspend fun <T> withOperationContext(block: suspend CoroutineScope.() -> T): T {
        val callerContext = currentCoroutineContext()
        callerContext.ensureActive()
        if (!operationJob.isActive) {
            throw ClientClosedException
        }
        // Retain the caller's dispatcher and context while giving the client ownership of the operation.
        val operation = javaScope.async(callerContext.minusKey(Job), start = CoroutineStart.UNDISPATCHED) {
            currentCoroutineContext().ensureActive()
            block()
        }
        return try {
            operation.await()
        } catch (cause: CancellationException) {
            operation.cancel(cause)
            withContext(NonCancellable) {
                operation.join()
            }
            throw cause
        }
    }

    private suspend inline fun doSend(
        httpRequest: HttpRequest,
        authorization: String?
    ) = httpClient.send(httpRequest).run {
        runCatching {
            use { process() }
        }.getOrElse {
            throw ApnsException("Failed to parse HTTP response, code: $code", it)
        }
    }.also {
        if (it is ApnsClientErrorResponse && it.reason == EXPIRED_PROVIDER_TOKEN_REASON) {
            authorization?.let { usedAuthorization -> providerToken?.invalidate(usedAuthorization) }
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun HttpResponse.process() = when (code) {
        HTTP_OK -> ApnsSuccessResponse(apnsId, apnsUniqueId)
        in HTTP_CREATED until HTTP_MULT_CHOICE -> {
            // APNs should not ever respond with 201-299. However, if it does accept this as success and
            // log a warning of this event in case this interpretation is not appropriate.
            logger.warn("Received response with unexpected status code {} from APNs peer", code)
            ApnsSuccessResponse(apnsId, apnsUniqueId, code)
        }
        in HTTP_BAD_REQUEST until HTTP_INTERNAL_ERROR ->
            jsonDeserializer.decodeFromStream(ApnsClientErrorResponse.serializer(), body!!).apply {
                apnsId = this@process.apnsId
                code = this@process.code
            }
        else -> ApnsServerErrorResponse(code, body?.bufferedReader(Charsets.UTF_8)?.use { it.readText() })
    }

    private val HttpResponse.apnsId: CharSequence
        get() = header(APNS_ID_HEADER)!!

    private val HttpResponse.apnsUniqueId: CharSequence?
        get() = header(APNS_UNIQUE_ID_HEADER)

    internal companion object {
        @JvmSynthetic
        val jsonDeserializer = Json {
            @OptIn(ExperimentalSerializationApi::class)
            explicitNulls = false
            ignoreUnknownKeys = true
        }
    }

    /**
     * A re-usable builder for constructing fully configured [ApnsClient] instances.
     */
    @NotThreadSafe
    public class Builder internal constructor() {
        private val logger = Logger()

        @JvmSynthetic
        internal var environment: ApnsEnvironment = ApnsEnvironment.PRODUCTION

        @JvmSynthetic
        internal var connectionAcquisitionTimeout: Duration? = null

        @JvmSynthetic
        internal var maximumConnections: Int? = null

        @JvmSynthetic
        internal var minimumConnections: Int? = null

        @JvmSynthetic
        internal var proxyAddress: InetSocketAddress? = null

        @JvmSynthetic
        internal var certificateClock: Clock = Clock.systemUTC()

        private lateinit var p12File: File
        private var keyPassword: CharArray? = null
        private var signingKey: ApnsSigningKey? = null
        private var executor: Executor? = null

        /**
         * TLS credentials for the client given as a pkcs12 file. This file must contain a single X.509 certificate
         * and private key pair, and the keystore password and alias password are assumed to be the same. The
         * credentials must correspond to the chosen APNs environment.
         */
        public fun clientCredentials(p12File: File, password: CharArray): Builder = apply {
            require(signingKey == null) { "APNs clients may not use both certificate and token credentials" }
            this.p12File = p12File
            keyPassword?.fill(0.toChar())
            keyPassword = password.copyOf()
        }

        /**
         * Configures token-based APNs authentication with an Apple-issued signing key.
         *
         * Clients may use either a signing key or TLS client credentials, but not both.
         */
        public fun signingKey(value: ApnsSigningKey): Builder = apply {
            require(keyPassword == null) { "APNs clients may not use both certificate and token credentials" }
            signingKey = value
        }

        public fun environment(value: ApnsEnvironment): Builder = apply {
            environment = value
        }

        @Suppress("NEWER_VERSION_IN_SINCE_KOTLIN")
        @SinceKotlin(UNREACHABLE_KOTLIN_VERSION)
        public fun executor(value: Executor): Builder = apply {
            executor = value
        }

        public fun connectionAcquisitionTimeout(value: Duration): Builder = apply {
            connectionAcquisitionTimeout = value
        }

        public fun maximumConnections(value: Int): Builder = apply {
            maximumConnections = value
        }

        public fun minimumConnections(value: Int): Builder = apply {
            minimumConnections = value
        }

        public fun proxy(host: String, port: Int): Builder = apply {
            proxyAddress = InetSocketAddress.createUnresolved(host, port)
        }

        @JvmSynthetic
        internal fun build() = try {
            internalBuild()
        } finally {
            keyPassword?.fill(0.toChar())
        }

        private fun internalBuild(): ApnsClient {
            require(keyPassword != null || signingKey != null) { "APNs credentials are not set" }
            val providerToken = signingKey?.let(::ApnsProviderToken)
            return ApnsClient(HttpClient {
                eventLoopGroupType = environment.eventLoopGroupType()
                host = environment.host
                port = environment.port
                requiresAlpn = false
                httpProperties = HttpClientProperties.OptionalHttpProperties(
                    connectionAcquisitionTimeout = connectionAcquisitionTimeout,
                    maximumConnectionAge = environment.maxConnectionAge(),
                    maximumConnections = maximumConnections,
                    minimumConnections = minimumConnections,
                    unresolvedProxyAddress = proxyAddress
                )
                useSystemProxy = true
                monitorConnectionHealth = ApnsEnvironment.PRODUCTION === environment &&
                    (proxyAddress != null || systemHttpsProxyAddress(environment.host) != null)
                concurrentRequestWatermark(
                    low = DEFAULT_REQUESTS_WATER_MARK_LOW,
                    high = DEFAULT_REQUESTS_WATER_MARK_HIGH
                )
                keyPassword?.let { keyPassword ->
                    FileInputStream(p12File).use {
                        it.pkcs12PrivateKeyEntry(keyPassword)
                    }.apply {
                        clientCredentials(privateKey, keyPassword, x509CertificateChain().validateValidity())
                    }
                }
            }, executor?.asCoroutineDispatcher(), providerToken)
        }

        private fun List<X509Certificate>.validateValidity() = apply {
            val validationInstant = certificateClock.instant()
            forEachIndexed { index, certificate ->
                try {
                    certificate.checkValidity(Date.from(validationInstant))
                } catch (exception: CertificateException) {
                    logger.error(
                        "APNs certificate chain entry {} from {} for {} failed validation at {}; " +
                            "valid from {} until {}",
                        index,
                        p12File.name,
                        environment,
                        validationInstant,
                        certificate.notBefore.toInstant(),
                        certificate.notAfter.toInstant(),
                        exception
                    )
                    throw exception
                }
            }
            val clientCertificate = first()
            logger.info(
                "APNs certificate {} for {} expires {}",
                p12File.name,
                environment,
                clientCertificate.notAfter.toInstant()
            )
            if (clientCertificate.willExpireWithin(7L.days, certificateClock)) {
                logger.warn("APNs certificate {} for {} will expire within 7 days", p12File.name, environment)
            }
        }
    }

    /**
     * @since 0.24.0
     */
    @ThreadSafe
    public inner class HealthComponent internal constructor() {
        /**
         * Performs a connectivity health check on this APNs client. This check does not send a request.
         *
         * @see [com.bloomberg.pushiko.http.HttpClient.ConnectivityHealthCheck.health]
         *
         * @since 0.24.0
         */
        @JvmField
        public val connectivity: HealthCheck = ConnectivityHealthCheck()
    }

    @ThreadSafe
    private inner class ConnectivityHealthCheck : HealthCheck {
        override suspend fun health(timeout: Duration) = httpClient.healthComponent.connectivity.health(timeout)

        override fun healthFuture(timeout: java.time.Duration) = javaScope.future {
            health(timeout.toKotlinDuration())
        }
    }

    @ThreadSafe
    public inner class MetricsComponent internal constructor() : com.bloomberg.pushiko.api.metrics.MetricsComponent {
        override val gauges: Gauges = object : Gauges {
            override suspend fun read(timeout: Duration) = httpClient.metricsComponent.gauges.read(timeout).let {
                Metrics(
                    connectionCount = it.connectionCount
                )
            }
        }
    }
}
