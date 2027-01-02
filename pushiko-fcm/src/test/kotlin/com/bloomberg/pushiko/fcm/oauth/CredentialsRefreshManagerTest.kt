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

package com.bloomberg.pushiko.fcm.oauth

import com.google.auth.Retryable
import com.google.auth.oauth2.AccessToken
import com.google.auth.oauth2.ServiceAccountCredentials
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.IOException
import java.util.Date
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.mockito.kotlin.doThrow

internal class CredentialsRefreshManagerTest {
    private val credentials = mock<ServiceAccountCredentials>()
    private lateinit var manager: CredentialsRefreshManager
    private val backOff = mock<BackOff>()
    private val coroutineDispatcher = Dispatchers.Default

    @BeforeTest
    fun setUp() {
        val iterator = sequence {
            yield(AccessToken(FAKE_TOKEN, Date(System.currentTimeMillis() + DEFAULT_EXPIRY_MILLIS)))
            yield(AccessToken(ANOTHER_FAKE_TOKEN, Date(System.currentTimeMillis() + DEFAULT_EXPIRY_MILLIS)))
        }.iterator()
        whenever(backOff.nextBackOffMillis()).thenReturn(DEFAULT_EXPIRY_MILLIS)
        whenever(credentials.refresh()).then {
            whenever(credentials.accessToken).thenReturn(iterator.next())
            true
        }
    }

    @AfterTest
    fun tearDown() {
        if (::manager.isInitialized) {
            manager.stop()
        }
    }

    @Test
    fun refreshSuccess() = runTest {
        val backOff = mock<BackOff>()
        val iterator = sequence {
            yield(0L)
            yield(DEFAULT_EXPIRY_MILLIS)
        }.iterator()
        whenever(backOff.nextBackOffMillis()).thenAnswer { iterator.next() }
        manager = CredentialsRefreshManager(credentials, Dispatchers.Unconfined, backOff)
        manager.joinStart()
        assertEquals(ANOTHER_FAKE_TOKEN, requireNotNull(credentials.accessToken).tokenValue)
        verify(backOff, times(1)).reset()
    }

    @Test
    fun backOffCanExpire() {
        val backOff = mock<BackOff>()
        whenever(backOff.nextBackOffMillis()).thenReturn(-1L)
        manager = CredentialsRefreshManager(credentials, Dispatchers.Unconfined, backOff)
        assertFailsWith<IllegalStateException> {
            runTest {
                manager.joinStart()
            }
        }
        verify(backOff, times(1)).nextBackOffMillis()
    }

    @Test
    fun startRetriesWithInitiallyNullAccessToken() {
        val credentials = mock<ServiceAccountCredentials>()
        val iterator = sequence {
            yield(AccessToken(FAKE_TOKEN, Date(System.currentTimeMillis() + DEFAULT_EXPIRY_MILLIS)))
        }.iterator()
        whenever(credentials.refresh()).then {
            whenever(credentials.accessToken).thenReturn(iterator.next())
        }
        manager = CredentialsRefreshManager(credentials, coroutineDispatcher, backOff)
        runTest {
            manager.joinStart()
        }
        verify(credentials, times(1)).refresh()
    }

    @Test
    fun startRejectsSuccessfulRefreshWithoutAccessToken() {
        manager = CredentialsRefreshManager(mock(), Dispatchers.Unconfined, backOff)
        assertFailsWith<IllegalArgumentException> {
            runTest {
                manager.joinStart()
            }
        }
    }

    @Test
    fun startFailsFastWhenRefreshFailureIsNonRetryable() = runTest {
        val credentials = mock<ServiceAccountCredentials>()
        val exception = NonRetryableIOException("invalid_grant")
        whenever(credentials.refresh()) doThrow exception
        manager = CredentialsRefreshManager(credentials, Dispatchers.Unconfined, backOff)
        assertFailsWith<IOException> {
            manager.joinStart()
        }.let {
            assertSame(exception, it)
        }
    }

    @Test
    fun keepAliveOpensRecoveryCircuitAfterNonRetryableFailure() = runTest {
        val credentials = mock<ServiceAccountCredentials>()
        val exception = NonRetryableIOException("invalid_grant")
        val accessToken = AccessToken(FAKE_TOKEN, Date(System.currentTimeMillis() + DEFAULT_EXPIRY_MILLIS))
        whenever(credentials.refresh()).then {
            whenever(credentials.accessToken).thenReturn(accessToken)
            true
        }.thenThrow(exception)
        val backOff = mock<BackOff>()
        whenever(backOff.nextBackOffMillis()).thenReturn(0L)
        val recoveryBackOff = mock<BackOff>()
        whenever(recoveryBackOff.nextBackOffMillis()).thenReturn(DEFAULT_EXPIRY_MILLIS)
        manager = CredentialsRefreshManager(credentials, Dispatchers.Unconfined, backOff, recoveryBackOff)

        manager.joinStart()

        assertSame(exception, assertFailsWith<IOException> { manager.refreshIfExpired() })
        verify(credentials, times(2)).refresh()
        verify(credentials, never()).refreshIfExpired()
        verify(backOff, times(1)).nextBackOffMillis()
        verify(recoveryBackOff, times(1)).nextBackOffMillis()
    }

    @Test
    fun keepAliveResumesAfterRecoveryProbeSucceeds() = runTest {
        val credentials = mock<ServiceAccountCredentials>()
        val exception = NonRetryableIOException("invalid_grant")
        val firstAccessToken = AccessToken(FAKE_TOKEN, Date(System.currentTimeMillis() + DEFAULT_EXPIRY_MILLIS))
        val recoveredAccessToken = AccessToken(
            ANOTHER_FAKE_TOKEN,
            Date(System.currentTimeMillis() + DEFAULT_EXPIRY_MILLIS)
        )
        whenever(credentials.refresh()).then {
            whenever(credentials.accessToken).thenReturn(firstAccessToken)
            true
        }.thenThrow(exception).then {
            whenever(credentials.accessToken).thenReturn(recoveredAccessToken)
            true
        }
        val backOff = mock<BackOff>()
        whenever(backOff.nextBackOffMillis()).thenReturn(0L, DEFAULT_EXPIRY_MILLIS)
        val recoveryBackOff = mock<BackOff>()
        whenever(recoveryBackOff.nextBackOffMillis()).thenReturn(0L)
        manager = CredentialsRefreshManager(credentials, Dispatchers.Unconfined, backOff, recoveryBackOff)

        manager.joinStart()
        manager.refreshIfExpired()

        assertSame(recoveredAccessToken, credentials.accessToken)
        verify(credentials, times(3)).refresh()
        verify(credentials, times(1)).refreshIfExpired()
        verify(backOff, times(1)).reset()
        verify(recoveryBackOff, times(1)).reset()
    }

    @Test
    fun startStopsAfterMaximumRetryableAttempts() = runTest {
        val credentials = mock<ServiceAccountCredentials>()
        val exception = RetryableIOException("retryable_error")
        whenever(credentials.refresh()) doThrow exception
        val maximumDelays = mutableListOf<Long>()
        manager = CredentialsRefreshManager(
            credentials = credentials,
            dispatcher = StandardTestDispatcher(testScheduler),
            backOff = backOff,
            startupRetryPolicy = OAuthStartupRetryPolicy(
                maximumAttempts = 3,
                timeoutMillis = 10_000L,
                initialBackOffMillis = 10L,
                maximumBackOffMillis = 100L
            ),
            startupJitter = {
                maximumDelays.add(it)
                it
            }
        )

        val failure = assertFailsWith<IOException> { manager.joinStart() }

        assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { it === exception })
        assertEquals(listOf(10L, 20L), maximumDelays)
        verify(credentials, times(3)).refresh()
    }

    @Test
    fun startStopsAfterConfiguredTimeout() = runTest {
        val credentials = mock<ServiceAccountCredentials>()
        whenever(credentials.refresh()) doThrow RetryableIOException("retryable_error")
        manager = CredentialsRefreshManager(
            credentials = credentials,
            dispatcher = StandardTestDispatcher(testScheduler),
            backOff = backOff,
            startupRetryPolicy = OAuthStartupRetryPolicy(
                maximumAttempts = 10,
                timeoutMillis = 25L,
                initialBackOffMillis = 20L,
                maximumBackOffMillis = 20L
            ),
            startupJitter = { it }
        )

        val failure = assertFailsWith<IOException> { manager.joinStart() }

        assertTrue(failure.message.orEmpty().contains("timed out"))
        verify(credentials, times(2)).refresh()
    }

    @Test
    fun startIsCancellable() {
        val credentials = mock<ServiceAccountCredentials>()
        val exception = RetryableIOException("retryable_error")
        whenever(credentials.refresh()) doThrow exception
        manager = CredentialsRefreshManager(credentials, Dispatchers.Unconfined, backOff)
        thread(start = true, isDaemon = true) {
            Thread.sleep(100L)
            manager.stop()
        }
        assertFailsWith<CancellationException> {
            runTest {
                manager.joinStart()
            }
        }
    }

    private companion object {
        private const val DEFAULT_EXPIRY_MILLIS = 10_000L * 1_000L
        private const val FAKE_TOKEN = "abc123"
        private const val ANOTHER_FAKE_TOKEN = "xyz456"
    }

    private class RetryableIOException(message: String) : IOException(message), Retryable {
        override fun isRetryable() = true

        override fun getRetryCount() = 0
    }

    private class NonRetryableIOException(message: String) : IOException(message), Retryable {
        override fun isRetryable() = false

        override fun getRetryCount() = 0
    }
}
