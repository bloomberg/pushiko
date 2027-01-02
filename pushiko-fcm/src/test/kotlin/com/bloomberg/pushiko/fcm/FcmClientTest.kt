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

package com.bloomberg.pushiko.fcm

import com.bloomberg.pushiko.api.exceptions.ClientClosedException
import com.bloomberg.pushiko.fcm.model.Error
import com.bloomberg.pushiko.fcm.oauth.Session
import com.bloomberg.pushiko.http.HttpClient
import com.bloomberg.pushiko.http.HttpClientProperties.Companion.OptionalHttpProperties
import com.bloomberg.pushiko.http.HttpResponse
import com.google.auth.Retryable
import com.google.auth.oauth2.ServiceAccountCredentials
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.mockito.invocation.InvocationOnMock
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import org.mockito.stubbing.Answer
import java.io.IOException
import java.util.Locale
import kotlin.reflect.jvm.isAccessible
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.INFINITE
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val PROJECT_ID = "foo"
private const val MAXIMUM_RETRY_DELAY_MILLIS = 60_000L
private val fakeSendPath = "/v1/projects/%s/messages:send".format(Locale.US, PROJECT_ID)

internal class FcmClientTest {
    private val httpClient = HttpClient {
        host = "fcm.googleapis.com"
        httpProperties = OptionalHttpProperties().copy(
            maximumConnections = 1,
            minimumConnections = 0
        )
    }

    @AfterTest
    fun tearDown(): Unit = runTest {
        httpClient.close()
    }

    /* TODO
    @Test
    fun projectId() {
        val session = mock<Session>().apply {
            whenever(projectId) doReturn "abc"
        }
        assertSame("abc", fcmClientConstructor().call(
            listOf(session), httpClient, null, MAXIMUM_RETRY_DELAY_MILLIS).projectId)
        verify(session, times(1)).projectId
    }
     */

    @Test
    fun duplicateProjectCredentialsAreRejected() {
        val first = mock<ServiceAccountCredentials> {
            on { projectId } doReturn "duplicate-project"
        }
        val second = mock<ServiceAccountCredentials> {
            on { projectId } doReturn "duplicate-project"
        }

        val exception = assertFailsWith<IllegalArgumentException> {
            FcmClient.Builder()
                .serviceAccountCredentials(listOf(first, second))
                .build()
        }

        assertEquals(
            "Duplicate FCM project ID 'duplicate-project'; configure each project only once",
            exception.message
        )
    }

    @Test
    fun close() = runTest {
        val session = mock<Session>().apply {
            whenever(sendPath) doReturn fakeSendPath
            whenever(currentAuthorization()) doReturn "fake"
        }
        val client = fcmClientConstructor().call(
            mapOf(PROJECT_ID to session), httpClient, null, MAXIMUM_RETRY_DELAY_MILLIS).apply {
            close()
        }
        verify(session, times(1)).close()
        assertFails {
            client.send(PROJECT_ID, FcmRequest {
                message {
                    token("abc")
                }
            })
        }
    }

    @Test
    fun closeTwice(): Unit = runTest {
        val session = mock<Session>().apply {
            whenever(sendPath) doReturn fakeSendPath
            whenever(currentAuthorization()) doReturn "fake"
        }
        val client = fcmClientConstructor().call(
            mapOf(PROJECT_ID to session), httpClient, null, MAXIMUM_RETRY_DELAY_MILLIS)
        client.close()
        client.close()
    }

    @Test
    fun fcmClientBuilder(): Unit = runTest {
        FcmClient {
            connectionAcquisitionTimeout(1L.minutes)
            maximumOAuthStartupAttempts(3)
            maximumRetryDelay(1L.minutes)
            maximumConnections(1)
            minimumConnections(0)
            oauthStartupTimeout(30L.seconds)
        }.run {
            withContext(Dispatchers.Default.limitedParallelism(1)) {
                metricsComponent.gauges.read(INFINITE).connectionCount
            }
        }.let {
            assertEquals(0, it)
        }
    }

    @Test
    fun exception(): Unit = runTest {
        val client = fcmClientConstructor().call(mapOf(PROJECT_ID to mock<Session>().apply {
            whenever(sendPath) doReturn fakeSendPath
            whenever(currentAuthorization()) doReturn "Bearer xyz"
        }), mock<HttpClient>().apply {
            whenever(send(any())) doThrow RuntimeException()
        }, null, MAXIMUM_RETRY_DELAY_MILLIS)
        assertFailsWith<RuntimeException> { client.send("", FcmRequest { message { token("abc") } }) }
    }

    @Test
    fun closedThenSendException(): Unit = runTest {
        val session = mock<Session>().apply {
            whenever(sendPath) doReturn fakeSendPath
            whenever(currentAuthorization()) doReturn "fake"
        }
        val client = fcmClientConstructor().call(
            mapOf(PROJECT_ID to session), httpClient, null, MAXIMUM_RETRY_DELAY_MILLIS)
        client.close()
        assertFailsWith<ClientClosedException> {
            client.send(PROJECT_ID, FcmRequest { message { token("abc") } })
        }
    }

    @Test
    fun success() = runTest {
        val httpResponse = mock<HttpResponse>().apply {
            whenever(code) doReturn 200
            whenever(body) doReturn Json.encodeToString(FcmSuccessResponse("xyz")).byteInputStream(Charsets.UTF_8)
        }
        val response = fcmClientConstructor().call(mapOf(PROJECT_ID to mock<Session>().apply {
            whenever(sendPath) doReturn fakeSendPath
            whenever(currentAuthorization()) doReturn "Bearer xyz"
        }), mock<HttpClient>().apply {
            whenever(send(any())) doReturn httpResponse
        }, null, MAXIMUM_RETRY_DELAY_MILLIS).send(PROJECT_ID, FcmRequest { message { token("abc") } })
        assertTrue(response is FcmSuccessResponse)
        assertEquals(200, response.code)
        assertEquals("xyz", response.name)
    }

    @Test
    fun clientError(): Unit = runTest {
        val httpResponse = mock<HttpResponse>().apply {
            whenever(code) doReturn 400
            whenever(body) doReturn Json.encodeToString(FcmClientErrorResponse(Error(
                400, "Requested entity was not found.", "NOT_FOUND", null))
            ).byteInputStream(Charsets.UTF_8)
        }
        val response = fcmClientConstructor().call(mapOf(PROJECT_ID to mock<Session>().apply {
            whenever(sendPath) doReturn fakeSendPath
            whenever(currentAuthorization()) doReturn "Bearer xyz"
        }), mock<HttpClient>().apply {
            whenever(send(any())) doReturn httpResponse
        }, null, MAXIMUM_RETRY_DELAY_MILLIS).send(PROJECT_ID, FcmRequest { message { token("abc") } })
        assertTrue(response is FcmClientErrorResponse)
        assertEquals(400, response.error.code)
        assertEquals("Requested entity was not found.", response.error.message)
        assertEquals("NOT_FOUND", response.error.status)
    }

    @Test
    fun serverError500(): Unit = runTest {
        val html = "<!DOCTYPE html></html>"
        val httpResponse = mock<HttpResponse>().apply {
            whenever(code) doReturn 500
            whenever(body) doReturn html.byteInputStream(Charsets.UTF_8)
        }
        val response = fcmClientConstructor().call(mapOf(PROJECT_ID to mock<Session>().apply {
            whenever(sendPath) doReturn fakeSendPath
            whenever(currentAuthorization()) doReturn "Bearer xyz"
        }), mock<HttpClient>().apply {
            whenever(send(any())) doReturn httpResponse
        }, null, MAXIMUM_RETRY_DELAY_MILLIS).send(PROJECT_ID, FcmRequest { message { token("abc") } })
        assertTrue(response is FcmServerErrorResponse)
        assertEquals(500, response.code)
        assertEquals(html, response.body)
    }

    @Test
    fun serverError503RetryAfterSeconds(): Unit = runTest {
        val request = FcmRequest { message { token("abc") } }
        val html = "<!DOCTYPE html></html>"
        val httpResponse = mock<HttpResponse>().apply {
            whenever(code) doReturn 503
            whenever(body) doAnswer { html.byteInputStream(Charsets.UTF_8) }
            whenever(header(eq("retry-after"))) doReturn "30"
        }
        val response = fcmClientConstructor().call(mapOf(PROJECT_ID to mock<Session>().apply {
            whenever(sendPath) doReturn fakeSendPath
            whenever(currentAuthorization()) doReturn "Bearer xyz"
        }), mock<HttpClient>().apply {
            whenever(send(any())) doReturn httpResponse
        }, null, MAXIMUM_RETRY_DELAY_MILLIS).send(PROJECT_ID, request)
        assertTrue(response is FcmServerErrorResponse)
        assertSame(request, response.request)
        assertEquals(503, response.code)
        assertEquals(html, response.body)
        assertEquals(30_000L, response.retryAfterMillis)
    }

    @Test
    fun serverError503RetryAfterDate() = runTest {
        val httpResponse = mock<HttpResponse>().apply {
            whenever(code) doReturn 503
            whenever(header(eq("retry-after"))) doReturn "Tue, 3 Jun 2008 11:05:30 GMT"
        }
        val response = fcmClientConstructor().call(mapOf(PROJECT_ID to mock<Session>().apply {
            whenever(sendPath) doReturn fakeSendPath
            whenever(currentAuthorization()) doReturn "Bearer xyz"
        }), mock<HttpClient>().apply {
            whenever(send(any())) doReturn httpResponse
        }, null, MAXIMUM_RETRY_DELAY_MILLIS).send(PROJECT_ID, FcmRequest { message { token("abc") } })
        assertTrue(response is FcmServerErrorResponse)
        assertEquals(0L, response.retryAfterMillis)
    }

    @Test
    fun serverError503RetryAfterAtMaximumRetries(): Unit = runTest {
        val request = FcmRequest { message { token("abc") } }
        val serverErrorResponse = mock<HttpResponse>().apply {
            whenever(code) doReturn 503
            whenever(body) doReturn "<!DOCTYPE html></html>".byteInputStream(Charsets.UTF_8)
            whenever(header(eq("retry-after"))) doReturn "60"
        }
        val serverSuccessResponse = mock<HttpResponse>().apply {
            whenever(code) doReturn 200
            whenever(body) doReturn Json.encodeToString(FcmSuccessResponse("xyz")).byteInputStream(Charsets.UTF_8)
        }
        val response = fcmClientConstructor().call(mapOf(PROJECT_ID to mock<Session>().apply {
            whenever(sendPath) doReturn fakeSendPath
            whenever(currentAuthorization()) doReturn "Bearer xyz"
        }), mock<HttpClient>().apply {
            whenever(send(any())) doAnswer object : Answer<HttpResponse> {
                private var count = 0

                override fun answer(invocation: InvocationOnMock) = when (count++) {
                    0 -> serverErrorResponse
                    else -> serverSuccessResponse
                }
            }
        }, null, MAXIMUM_RETRY_DELAY_MILLIS).send(PROJECT_ID, request)
        assertTrue(response is FcmSuccessResponse)
        assertEquals(200, response.code)
    }

    @Test
    fun automaticRetryReadsLatestAuthorization() = runTest {
        val retryResponse = mock<HttpResponse>().apply {
            whenever(code) doReturn 502
            whenever(body) doAnswer { ByteArray(0).inputStream() }
            whenever(header(eq("retry-after"))) doReturn "0"
        }
        val successResponse = mock<HttpResponse>().apply {
            whenever(code) doReturn 200
            whenever(body) doReturn Json.encodeToString(
                FcmSuccessResponse("xyz")
            ).byteInputStream(Charsets.UTF_8)
        }
        val session = mock<Session>().apply {
            whenever(sendPath) doReturn fakeSendPath
            whenever(currentAuthorization()).thenReturn("Bearer first", "Bearer second")
        }
        val clientHttpClient = mock<HttpClient>().apply {
            whenever(send(any())) doAnswer object : Answer<HttpResponse> {
                private var count = 0

                override fun answer(invocation: InvocationOnMock) = if (count++ == 0) {
                    retryResponse
                } else {
                    successResponse
                }
            }
        }

        val response = fcmClientConstructor().call(
            mapOf(PROJECT_ID to session),
            clientHttpClient,
            null,
            MAXIMUM_RETRY_DELAY_MILLIS
        ).send(PROJECT_ID, FcmRequest { message { token("abc") } })

        assertTrue(response is FcmSuccessResponse)
        verifyBlocking(session, times(2)) {
            currentAuthorization()
        }
    }

    @Test
    fun serverError503RetryAfterExceedsMaximumDoesNotRetry(): Unit = runTest {
        val request = FcmRequest { message { token("abc") } }
        val httpResponse = mock<HttpResponse>().apply {
            whenever(code) doReturn 503
            whenever(body) doReturn "<!DOCTYPE html></html>".byteInputStream(Charsets.UTF_8)
            whenever(header(eq("retry-after"))) doReturn "61"
        }
        val clientHttpClient = mock<HttpClient>().apply {
            whenever(send(any())) doReturn httpResponse
        }
        val response = fcmClientConstructor().call(mapOf(PROJECT_ID to mock<Session>().apply {
            whenever(sendPath) doReturn fakeSendPath
            whenever(currentAuthorization()) doReturn "Bearer xyz"
        }), clientHttpClient, null, MAXIMUM_RETRY_DELAY_MILLIS).send(PROJECT_ID, request)
        assertTrue(response is FcmServerErrorResponse)
        assertSame(request, response.request)
        assertEquals(61_000L, response.retryAfterMillis)
        verifyBlocking(clientHttpClient, times(1)) {
            send(any())
        }
    }

    @Test
    fun serverError502RetryAfterExceedsMaximumDoesNotRetry(): Unit = runTest {
        val request = FcmRequest { message { token("abc") } }
        val httpResponse = mock<HttpResponse>().apply {
            whenever(code) doReturn 502
            whenever(body) doReturn "<!DOCTYPE html></html>".byteInputStream(Charsets.UTF_8)
            whenever(header(eq("retry-after"))) doReturn "61"
        }
        val clientHttpClient = mock<HttpClient>().apply {
            whenever(send(any())) doReturn httpResponse
        }
        val response = fcmClientConstructor().call(mapOf(PROJECT_ID to mock<Session>().apply {
            whenever(sendPath) doReturn fakeSendPath
            whenever(currentAuthorization()) doReturn "Bearer xyz"
        }), clientHttpClient, null, MAXIMUM_RETRY_DELAY_MILLIS).send(PROJECT_ID, request)
        assertTrue(response is FcmServerErrorResponse)
        assertSame(request, response.request)
        assertEquals(61_000L, response.retryAfterMillis)
        verifyBlocking(clientHttpClient, times(1)) {
            send(any())
        }
    }

    @Test
    fun maximumRetryDelayMustBePositiveAndFinite() {
        assertFailsWith<IllegalArgumentException> {
            FcmClient.Builder().maximumRetryDelay(0L.milliseconds)
        }
        assertFailsWith<IllegalArgumentException> {
            FcmClient.Builder().maximumRetryDelay(INFINITE)
        }
    }

    @Test
    fun oauthStartupRetryConfigurationMustBePositiveAndFinite() {
        assertFailsWith<IllegalArgumentException> {
            FcmClient.Builder().maximumOAuthStartupAttempts(0)
        }
        assertFailsWith<IllegalArgumentException> {
            FcmClient.Builder().oauthStartupTimeout(0L.milliseconds)
        }
        assertFailsWith<IllegalArgumentException> {
            FcmClient.Builder().oauthStartupTimeout(INFINITE)
        }
    }

    @Test
    fun oauthStartupTimeoutAppliedToCredentialSessions() = runTest {
        val projectId = "startup-project"
        val credentials = mock<ServiceAccountCredentials>().apply {
            whenever(this.projectId) doReturn projectId
            whenever(refresh()) doThrow RetryableIOException("retryable_error")
        }
        val client = FcmClient.Builder().apply {
            serviceAccountCredentials(listOf(credentials))
            maximumOAuthStartupAttempts(Int.MAX_VALUE)
            minimumConnections(0)
            oauthStartupTimeout(25L.milliseconds)
        }.build()

        try {
            val failure = withContext(Dispatchers.Default.limitedParallelism(1)) {
                assertFailsWith<IOException> {
                    withTimeout(5L.seconds) {
                        client.joinStart()
                    }
                }
            }
            assertEquals(
                "Startup OAuth refresh timed out for $projectId after 25 milliseconds",
                failure.message
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun emptyClientErrorPreservesStatusContext(): Unit = runTest {
        val request = FcmRequest { message { token("abc") } }
        val httpResponse = mock<HttpResponse>().apply {
            whenever(code) doReturn 401
            whenever(body) doReturn ByteArray(0).inputStream()
        }
        val response = fcmClientConstructor().call(mapOf(PROJECT_ID to mock<Session>().apply {
            whenever(sendPath) doReturn fakeSendPath
            whenever(currentAuthorization()) doReturn "Bearer xyz"
        }), mock<HttpClient>().apply {
            whenever(send(any())) doReturn httpResponse
        }, null, MAXIMUM_RETRY_DELAY_MILLIS).send(PROJECT_ID, request)
        assertTrue(response is FcmUnstructuredClientErrorResponse)
        assertSame(request, response.request)
        assertEquals(401, response.code)
        assertEquals("", response.body)
        assertNull(response.retryAfterMillis)
    }

    @Test
    fun htmlTooManyRequestsPreservesStatusAndRetryAfter(): Unit = runTest {
        val request = FcmRequest { message { token("abc") } }
        val html = "<!DOCTYPE html><title>Too many requests</title>"
        val httpResponse = mock<HttpResponse>().apply {
            whenever(code) doReturn 429
            whenever(body) doReturn html.byteInputStream(Charsets.UTF_8)
            whenever(header(eq("retry-after"))) doReturn "30"
        }
        val response = fcmClientConstructor().call(mapOf(PROJECT_ID to mock<Session>().apply {
            whenever(sendPath) doReturn fakeSendPath
            whenever(currentAuthorization()) doReturn "Bearer xyz"
        }), mock<HttpClient>().apply {
            whenever(send(any())) doReturn httpResponse
        }, null, MAXIMUM_RETRY_DELAY_MILLIS).send(PROJECT_ID, request)
        assertTrue(response is FcmUnstructuredClientErrorResponse)
        assertSame(request, response.request)
        assertEquals(429, response.code)
        assertEquals(html, response.body)
        assertEquals(30_000L, response.retryAfterMillis)
    }

    @Test
    fun unstructuredClientErrorBodyIsBounded(): Unit = runTest {
        val httpResponse = mock<HttpResponse>().apply {
            whenever(code) doReturn 429
            whenever(body) doReturn ByteArray(256 * 1_024 + 1) { 'x'.code.toByte() }.inputStream()
        }
        val response = fcmClientConstructor().call(mapOf(PROJECT_ID to mock<Session>().apply {
            whenever(sendPath) doReturn fakeSendPath
            whenever(currentAuthorization()) doReturn "Bearer xyz"
        }), mock<HttpClient>().apply {
            whenever(send(any())) doReturn httpResponse
        }, null, MAXIMUM_RETRY_DELAY_MILLIS).send(
            PROJECT_ID, FcmRequest { message { token("abc") } })
        assertTrue(response is FcmUnstructuredClientErrorResponse)
        assertEquals(256 * 1_024, response.body?.length)
    }

    @Test
    fun timeoutRequest(): Unit = runTest {
        val client = fcmClientConstructor().call(mapOf(PROJECT_ID to mock<Session>().apply {
            whenever(sendPath) doReturn fakeSendPath
            whenever(currentAuthorization()) doReturn "Bearer xyz"
        }), mock<HttpClient> {
            onBlocking { send(any()) } doSuspendableAnswer {
                delay(1L.minutes)
                fail("Timeout was expected")
            }
        }, null, MAXIMUM_RETRY_DELAY_MILLIS)
        assertFailsWith<TimeoutCancellationException> {
            withTimeout(100L.milliseconds) {
                client.send(PROJECT_ID, FcmRequest { message { token("abc") } })
            }
        }
    }

    private fun fcmClientConstructor() = FcmClient::class.constructors.first().apply { isAccessible = true }

    private class RetryableIOException(message: String) : IOException(message), Retryable {
        override fun isRetryable() = true

        override fun getRetryCount() = 0
    }
}
