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

@file:JvmName("FcmClients")

package com.bloomberg.pushiko.fcm

import com.bloomberg.pushiko.api.exceptions.ClientClosedException
import com.bloomberg.pushiko.api.metrics.Gauges
import com.bloomberg.pushiko.api.metrics.Metrics
import com.bloomberg.pushiko.commons.UNREACHABLE_KOTLIN_VERSION
import com.bloomberg.pushiko.commons.coroutines.CommonPoolDispatcher
import com.bloomberg.pushiko.commons.slf4j.Logger
import com.bloomberg.pushiko.commons.strings.commonPluralSuffix
import com.bloomberg.pushiko.fcm.annotations.FcmMarker
import com.bloomberg.pushiko.fcm.exceptions.FcmException
import com.bloomberg.pushiko.fcm.oauth.CredentialsSession
import com.bloomberg.pushiko.fcm.oauth.GoogleCredentials
import com.bloomberg.pushiko.fcm.oauth.OAuthStartupRetryPolicy
import com.bloomberg.pushiko.fcm.oauth.Session
import com.bloomberg.pushiko.health.HealthCheck
import com.bloomberg.pushiko.http.HttpClient
import com.bloomberg.pushiko.http.HttpClientProperties.Companion.OptionalHttpProperties
import com.bloomberg.pushiko.http.HttpRequest
import com.bloomberg.pushiko.http.HttpResponse
import com.bloomberg.pushiko.http.exceptions.HttpClientClosedException
import com.bloomberg.pushiko.http.retryAfterMillis
import com.bloomberg.pushiko.proxies.systemHttpsProxyAddress
import com.google.auth.oauth2.ServiceAccountCredentials
import kotlinx.coroutines.CancellationException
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.future
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import java.io.BufferedReader
import java.io.File
import java.net.HttpURLConnection
import java.net.HttpURLConnection.HTTP_BAD_REQUEST
import java.net.HttpURLConnection.HTTP_CREATED
import java.net.HttpURLConnection.HTTP_INTERNAL_ERROR
import java.net.HttpURLConnection.HTTP_MULT_CHOICE
import java.net.HttpURLConnection.HTTP_OK
import java.net.InetSocketAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.function.Consumer
import javax.annotation.concurrent.ThreadSafe
import org.jetbrains.annotations.VisibleForTesting
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toKotlinDuration
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch

private const val FCM_HOST = "fcm.googleapis.com"
private const val FCM_PORT = 443

// Empirically the Firebase Cloud Messaging peer has allowed up to 100 concurrent requests per connection.
private const val LOW_WATERMARK = 30L
private const val HIGH_WATERMARK = 150L

private const val MAX_RETRIES_DEFAULT = 2
private const val INITIAL_BACKOFF_MILLIS = 1_000L
private const val BAD_GATEWAY_BACKOFF_MILLIS = 30_000L
private const val MAXIMUM_RETRY_DELAY_MILLIS_DEFAULT = 60_000L
private const val POST = "POST"
private const val AUTHORIZATION_HEADER = "authorization"
private const val CONTENT_TYPE_HEADER = "content-type"
private const val JSON_UTF8_CONTENT_TYPE = "application/json; charset=UTF-8"
private const val MAXIMUM_ERROR_BODY_BYTES = 256 * 1_024

@OptIn(ExperimentalContracts::class)
@FcmMarker
@JvmSynthetic
public fun FcmClient(block: FcmClient.Builder.() -> Unit): FcmClient {
    contract {
        callsInPlace(block, InvocationKind.EXACTLY_ONCE)
    }
    return FcmClient.Builder().apply(block).build()
}

@Suppress("NEWER_VERSION_IN_SINCE_KOTLIN")
@SinceKotlin(UNREACHABLE_KOTLIN_VERSION)
public fun FcmClient(consumer: Consumer<FcmClient.Builder>): FcmClient = FcmClient(consumer::accept)

/**
 * A client for sending push notification messages to Firebase Cloud Messaging (FCM).
 *
 * Clients internally use the shared HTTP connection pool for connecting to FCM. They are inherently thread-safe and
 * normally intended to live until the JVM begins shutting down. Clients gracefully close in an orderly manner,
 * releasing their connections resources and closing their session. Once closed, clients can no longer be used to send
 * any notification requests.
 *
 * @see <a href="https://firebase.google.com/docs/cloud-messaging">Firebase Cloud Messaging documentation</a>
 *
 * @since 0.1.0
 */
@ThreadSafe
public class FcmClient private constructor(
    private val sessions: Map<String, Session>,
    private val httpClient: HttpClient,
    javaDispatcher: CoroutineDispatcher? = null,
    private val maximumRetryDelayMillis: Long = MAXIMUM_RETRY_DELAY_MILLIS_DEFAULT
) {
    /**
     * @since 0.24.0
     */
    @JvmField
    public val healthComponent: HealthComponent = HealthComponent()

    @JvmField
    public val metricsComponent: MetricsComponent = MetricsComponent()

    private val logger = Logger()
    private val lifecycleJob = SupervisorJob()
    private val operationJob = SupervisorJob(lifecycleJob)
    private val javaScope = CoroutineScope(operationJob + (javaDispatcher ?: CommonPoolDispatcher))
    private val closeJob = CoroutineScope(javaScope.coroutineContext + lifecycleJob).async(start = CoroutineStart.LAZY) {
        try {
            operationJob.cancelAndJoin()
            httpClient.close()
        } finally {
            try {
                sessions.entries.forEach {
                    it.value.runCatching(Session::close).onFailure { e ->
                        logger.warn("Error closing session {}", it.key, e)
                    }
                }
            } finally {
                lifecycleJob.complete()
            }
        }
    }

    /**
     * Suspends the current coroutine until this [FcmClient] has completed startup preparation.
     *
     * This includes:
     * - starting OAuth sessions for all configured projects;
     * - starting credential keep-alive refresh loops, and
     * - pre-populating the internal HTTP connection pool.
     *
     * Callers should await this successfully before sending notifications, otherwise requests may
     * race with bootstrap initialization.
     *
     * @throws CancellationException if the job of the coroutine context is cancelled or completed.
     *
     * @since 0.19.0
     */
    @JvmSynthetic
    public suspend fun joinStart(): Unit = withOperationContext {
        launch {
            httpClient.prepare()
        }
        sessions.values.chunked(size = 8).forEach { sessions ->
            sessions.map { session ->
                launch {
                    session.joinStart()
                }
            }.joinAll()
        }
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
     * Sends a push notification request to Firebase Cloud Messaging (FCM).
     *
     * Even if this attempt is completed successfully, the onward delivery of the notification from FCM to the
     * intended receiver (such as an Android app) is not necessarily immediate and is not guaranteed to succeed.
     *
     * Requests that meet with a client error response should not be retried (with the possible exception of a 429
     * response). Unregistered or invalid message tokens as cited in error responses should not be re-used.
     *
     * Even if the request has failed with an exception the notification might still make it to the intended receiver.
     * Callers might retry failed requests after a suggested time period, once the underlying issue is resolved.
     *
     * @param request to send to FCM.
     *
     * @return the parsed response received from FCM.
     *
     * @throws CancellationException if the job of the coroutine context is cancelled or completed.
     * @throws ClientClosedException if the client is closed.
     * @throws java.io.IOException
     *
     * @since 0.1.0
     */
    @JvmSynthetic
    public suspend fun send(
        projectId: String,
        request: FcmRequest
    ): FcmResponse = withOperationContext {
        runCatching {
            val session = requireNotNull(sessions[projectId]) { "Unrecognised project: '$projectId'" }
            doSend(session, request, MAX_RETRIES_DEFAULT, INITIAL_BACKOFF_MILLIS)
        }.getOrElse {
            throw if (it is HttpClientClosedException) {
                ClientClosedException
            } else {
                it
            }
        }
    }

    /**
     * Sends a push notification request to Firebase Cloud Messaging (FCM).
     *
     * @param request to send to FCM.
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
    public fun sendFuture(
        projectId: String,
        request: FcmRequest
    ): CompletableFuture<FcmResponse> = javaScope.future(
        start = CoroutineStart.UNDISPATCHED
    ) {
        send(projectId, request)
    }

    /**
     * Cancels and waits for startup and send operations, then closes HTTP resources and credential sessions.
     * Once closing begins, this client can no longer be used to send notification requests.
     * Cancelling this call only stops the caller waiting; shutdown continues. Repeated calls await the same result.
     *
     * @throws CancellationException if the job of the coroutine context is cancelled or completed.
     *
     * @since 0.1.0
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

    private suspend fun doSend(
        session: Session,
        fcmRequest: FcmRequest,
        retries: Int,
        backOffMillis: Long
    ): FcmResponse {
        val authorization = session.currentAuthorization()
        val response = httpClient.send(HttpRequest {
            method(POST)
            authority(FCM_HOST)
            path(session.sendPath)
            header(AUTHORIZATION_HEADER, authorization)
            header(CONTENT_TYPE_HEADER, JSON_UTF8_CONTENT_TYPE)
            body(fcmRequest.payload)
        }).run {
            runCatching {
                use {
                    process(fcmRequest)
                }
            }.getOrElse {
                throw FcmException("Failed to parse HTTP response, code: $code", it)
            }
        }
        return if (retries > 0 && response is FcmServerErrorResponse) {
            retryServerError(response, session, fcmRequest, retries, backOffMillis)
        } else {
            response
        }
    }

    private suspend fun retryServerError(
        response: FcmServerErrorResponse,
        session: Session,
        fcmRequest: FcmRequest,
        retries: Int,
        backOffMillis: Long
    ): FcmResponse = when (response.code) {
        HttpURLConnection.HTTP_BAD_GATEWAY -> retryBadGateway(response, session, fcmRequest)
        HttpURLConnection.HTTP_UNAVAILABLE -> retryUnavailable(
            response, session, fcmRequest, retries, backOffMillis)
        else -> response
    }

    private suspend fun retryBadGateway(
        response: FcmServerErrorResponse,
        session: Session,
        fcmRequest: FcmRequest
    ): FcmResponse {
        // Firebase has been seen to respond with HTML saying it had encountered a temporary error and could not
        // complete the request, and that the request should be retried in 30 seconds time.
        val intervalMillis = response.retryAfterMillis ?: BAD_GATEWAY_BACKOFF_MILLIS
        if (!isRetryDelayAllowed(response.code, intervalMillis)) {
            return response
        }
        logger.info("Encountered {}, retrying request once in {} milliseconds", response.code, intervalMillis)
        delay(intervalMillis)
        return doSend(session, fcmRequest, 0, 0L)
    }

    private suspend fun retryUnavailable(
        response: FcmServerErrorResponse,
        session: Session,
        fcmRequest: FcmRequest,
        retries: Int,
        backOffMillis: Long
    ): FcmResponse {
        // Firebase responds with a 503 when the server is overloaded and asks that the request be retried in this
        // case. The scheduling of the retry must honour the retry-after header if this is included in the response
        // and follow an exponential back-off mechanism.
        // ref: https://firebase.google.com/docs/reference/fcm/rest/v1/ErrorCode
        val intervalMillis = maxOf(response.retryAfterMillis ?: 0L, backOffMillis)
        if (!isRetryDelayAllowed(response.code, intervalMillis)) {
            return response
        }
        logger.info("Encountered {}, retrying request with {} attempt{} remaining", response.code,
            retries, retries.commonPluralSuffix())
        delay(intervalMillis)
        return doSend(session, fcmRequest, retries - 1, backOffMillis shl 1)
    }

    private fun isRetryDelayAllowed(code: Int, intervalMillis: Long): Boolean {
        if (intervalMillis <= maximumRetryDelayMillis) {
            return true
        }
        logger.info(
            "Encountered {}, not retrying because the retry delay of {} milliseconds exceeds the configured " +
                "maximum of {} milliseconds",
            code,
            intervalMillis,
            maximumRetryDelayMillis
        )
        return false
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun HttpResponse.process(request: FcmRequest) = when (code) {
        HTTP_OK -> json.decodeFromStream(FcmSuccessResponse.serializer(), body!!)
        in HTTP_CREATED until HTTP_MULT_CHOICE -> json.decodeFromStream(
            FcmSuccessResponse.serializer(),
            body!!
        ).apply {
            code = this@process.code
        }
        in HTTP_BAD_REQUEST until HTTP_INTERNAL_ERROR -> processClientError(request)
        else -> FcmServerErrorResponse(
            request,
            code,
            body?.bufferedReader(Charsets.UTF_8)?.use(BufferedReader::readText),
            retryAfterMillis()
        )
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun HttpResponse.processClientError(request: FcmRequest): FcmResponse {
        val responseBody = body?.use { it.readNBytes(MAXIMUM_ERROR_BODY_BYTES + 1) }
        if (responseBody != null && responseBody.size <= MAXIMUM_ERROR_BODY_BYTES) {
            try {
                return json.decodeFromStream(FcmClientErrorResponse.serializer(), responseBody.inputStream())
            } catch (_: SerializationException) {
                // Proxies and gateways do not necessarily return the documented FCM error schema.
            }
        }
        return FcmUnstructuredClientErrorResponse(
            request,
            code,
            responseBody?.let {
                it.copyOf(minOf(it.size, MAXIMUM_ERROR_BODY_BYTES)).toString(Charsets.UTF_8)
            },
            retryAfterMillis()
        )
    }

    public class Builder internal constructor() {
        private var executor: Executor? = null
        private val metadata = mutableListOf<File>()
        private val injectedCredentials = mutableListOf<ServiceAccountCredentials>()

        @JvmSynthetic
        internal var connectionAcquisitionTimeout: Duration? = null

        @JvmSynthetic
        internal var maximumConnections: Int? = null

        @JvmSynthetic
        internal var minimumConnections: Int? = null

        private var maximumRetryDelay: Duration = MAXIMUM_RETRY_DELAY_MILLIS_DEFAULT.milliseconds

        private var oauthStartupRetryPolicy = OAuthStartupRetryPolicy()

        private var proxyAddress: InetSocketAddress? = systemHttpsProxyAddress(FCM_HOST)

        @Suppress("NEWER_VERSION_IN_SINCE_KOTLIN")
        @SinceKotlin(UNREACHABLE_KOTLIN_VERSION)
        public fun executor(value: Executor): Builder = apply {
            executor = value
        }

        @Suppress("NEWER_VERSION_IN_SINCE_KOTLIN")
        @SinceKotlin(UNREACHABLE_KOTLIN_VERSION)
        public fun connectionAcquisitionTimeout(value: java.time.Duration): Builder = apply {
            connectionAcquisitionTimeout(value.toKotlinDuration())
        }

        @JvmSynthetic
        public fun connectionAcquisitionTimeout(value: Duration): Builder = apply {
            connectionAcquisitionTimeout = value
        }

        public fun metadata(files: Iterable<File>): Builder = apply {
            metadata.addAll(files)
        }

        @JvmSynthetic
        @VisibleForTesting
        internal fun serviceAccountCredentials(credentials: Iterable<ServiceAccountCredentials>): Builder = apply {
            injectedCredentials.addAll(credentials)
        }

        public fun maximumConnections(value: Int): Builder = apply {
            maximumConnections = value
        }

        public fun minimumConnections(value: Int): Builder = apply {
            minimumConnections = value
        }

        /**
         * Sets the maximum number of OAuth token refresh attempts made while starting the client. The initial request
         * counts as one attempt. The default is five attempts.
         */
        public fun maximumOAuthStartupAttempts(value: Int): Builder = apply {
            require(value > 0) { "Maximum OAuth startup attempts must be positive" }
            oauthStartupRetryPolicy = oauthStartupRetryPolicy.copy(maximumAttempts = value)
        }

        /**
         * Sets the total time allowed for OAuth token refresh attempts while starting the client. The default is one
         * minute.
         */
        @Suppress("NEWER_VERSION_IN_SINCE_KOTLIN")
        @SinceKotlin(UNREACHABLE_KOTLIN_VERSION)
        public fun oauthStartupTimeout(value: java.time.Duration): Builder = apply {
            oauthStartupTimeout(value.toKotlinDuration())
        }

        /**
         * Sets the total time allowed for OAuth token refresh attempts while starting the client. The default is one
         * minute.
         */
        @JvmSynthetic
        public fun oauthStartupTimeout(value: Duration): Builder = apply {
            require(value.isFinite() && value.inWholeMilliseconds > 0L) {
                "OAuth startup timeout must be finite and at least one millisecond"
            }
            oauthStartupRetryPolicy = oauthStartupRetryPolicy.copy(timeoutMillis = value.inWholeMilliseconds)
        }

        /**
         * Sets the maximum delay that automatic FCM retries will honour. If a response requests a longer delay,
         * the response is returned to the caller without an automatic retry. The default is one minute.
         */
        @Suppress("NEWER_VERSION_IN_SINCE_KOTLIN")
        @SinceKotlin(UNREACHABLE_KOTLIN_VERSION)
        public fun maximumRetryDelay(value: java.time.Duration): Builder = apply {
            maximumRetryDelay(value.toKotlinDuration())
        }

        /**
         * Sets the maximum delay that automatic FCM retries will honour. If a response requests a longer delay,
         * the response is returned to the caller without an automatic retry. The default is one minute.
         */
        @JvmSynthetic
        public fun maximumRetryDelay(value: Duration): Builder = apply {
            require(value.isFinite() && value.inWholeMilliseconds > 0L) {
                "Maximum retry delay must be finite and at least one millisecond."
            }
            maximumRetryDelay = value
        }

        public fun proxy(host: String, port: Int): Builder = apply {
            proxyAddress = InetSocketAddress.createUnresolved(host, port)
        }

        @JvmSynthetic
        internal fun build() = FcmClient(
            (metadata.map { GoogleCredentials(it, proxyAddress) } + injectedCredentials)
                .associateUniqueSessions(oauthStartupRetryPolicy),
            HttpClient {
                host = FCM_HOST
                port = FCM_PORT
                httpProperties = OptionalHttpProperties(
                    connectionAcquisitionTimeout = connectionAcquisitionTimeout,
                    // Empirically Firebase Cloud Messaging closes long-lived h2 connections after 1 hour.
                    maximumConnectionAge = 59L.minutes,
                    maximumConnections = maximumConnections,
                    minimumConnections = minimumConnections,
                    unresolvedProxyAddress = proxyAddress
                )
                requiresAlpn = true
                // Empirically Firebase Cloud Messaging closes connections after 3 HTTP pings with no requests.
                monitorConnectionHealth = false
                concurrentRequestWatermark(LOW_WATERMARK, HIGH_WATERMARK)
            },
            executor?.asCoroutineDispatcher(),
            maximumRetryDelay.inWholeMilliseconds
        )
    }

    /**
     * @since 0.24.0
     */
    @ThreadSafe
    public inner class HealthComponent internal constructor() {
        /**
         * Performs a connectivity health check on this FCM client. This check does not send a request.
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

    private companion object {
        val json = Json {
            allowStructuredMapKeys = false
            @OptIn(ExperimentalSerializationApi::class)
            explicitNulls = false
            ignoreUnknownKeys = true
            prettyPrint = false
            useAlternativeNames = false
        }
    }
}

private fun Iterable<ServiceAccountCredentials>.associateUniqueSessions(
    startupRetryPolicy: OAuthStartupRetryPolicy
): Map<String, Session> = buildMap {
    this@associateUniqueSessions.forEach { credentials ->
        val session = CredentialsSession.create(credentials, startupRetryPolicy = startupRetryPolicy)
        require(putIfAbsent(session.projectId, session) == null) {
            "Duplicate FCM project ID '${session.projectId}'; configure each project only once"
        }
    }
}
