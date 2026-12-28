/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.accountaction

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ErrorResolverTest {

    @Before
    fun setUp() {
        NoResolutionState.clear("child@example.com")
    }

    @Test
    fun parseMultilineThirdPartySupervisionError() {
        val raw = "Error=ThirdPartyDeviceManagementRequired\nErrorCode=SupervisionDM"
        val details = parseAuthErrorResponse(raw)
        assertEquals("ThirdPartyDeviceManagementRequired", details.error)
        assertEquals("SupervisionDM", details.errorCode)
    }

    @Test
    fun parseCrLfAndWhitespace() {
        val raw = "  Error = ThirdPartyDeviceManagementRequired \r\n ErrorCode = SupervisionDM \r\n"
        val details = parseAuthErrorResponse(raw)
        assertEquals("ThirdPartyDeviceManagementRequired", details.error)
        assertEquals("SupervisionDM", details.errorCode)
    }

    @Test
    fun parseBareErrorStringHasNullFields() {
        val details = parseAuthErrorResponse("BadAuthentication")
        assertNull(details.error)
        assertNull(details.errorCode)
    }

    @Test
    fun parseIgnoresEmptyValues() {
        val details = parseAuthErrorResponse("Error=\nErrorCode=SupervisionDM")
        assertNull(details.error)
        assertEquals("SupervisionDM", details.errorCode)
    }

    @Test
    fun backoffCachesWithoutExtendingWindowAndExpires() {
        val account = "child@example.com"
        val raw = "Error=ThirdPartyDeviceManagementRequired\nErrorCode=SupervisionDM"
        val t0 = 1_000_000L

        NoResolutionState.recordFailure(
            account,
            raw,
            THIRD_PARTY_DEVICE_MANAGEMENT_REQUIRED,
            NoResolutionReason.SUPERVISION_DEVICE_MANAGEMENT_NOT_SUPPORTED,
            nowMillis = t0
        )

        // Retrying the same failure inside the window must not extend recordedAtMillis.
        val tRetry = t0 + NoResolutionState.BACKOFF_WINDOW_MILLIS - 1_000L
        NoResolutionState.recordFailure(
            account,
            raw,
            THIRD_PARTY_DEVICE_MANAGEMENT_REQUIRED,
            NoResolutionReason.SUPERVISION_DEVICE_MANAGEMENT_NOT_SUPPORTED,
            nowMillis = tRetry
        )

        val active = NoResolutionState.getActiveFailure(account, nowMillis = tRetry)
        assertNotNull(active)
        assertEquals(t0, active!!.recordedAtMillis)
        assertEquals(raw, active.rawMessage)

        val expired = NoResolutionState.getActiveFailure(account, nowMillis = t0 + NoResolutionState.BACKOFF_WINDOW_MILLIS)
        assertNull(expired)
    }

    @Test
    fun notificationCooldownSuppressesDuplicatesAndResetsOnClear() {
        val account = "child@example.com"
        val t0 = 2_000_000L

        assertTrue(NoResolutionState.shouldNotify(account, nowMillis = t0))
        assertFalse(NoResolutionState.shouldNotify(account, nowMillis = t0 + 1_000L))
        assertFalse(NoResolutionState.shouldNotify(account, nowMillis = t0 + NoResolutionState.NOTIFICATION_COOLDOWN_MILLIS - 1L))
        assertTrue(NoResolutionState.shouldNotify(account, nowMillis = t0 + NoResolutionState.NOTIFICATION_COOLDOWN_MILLIS))

        NoResolutionState.clear(account)
        assertTrue(NoResolutionState.shouldNotify(account, nowMillis = t0 + NoResolutionState.NOTIFICATION_COOLDOWN_MILLIS + 1L))
    }

    @Test
    fun clearRemovesBothBackoffAndNotificationState() {
        val account = "child@example.com"
        val t0 = 3_000_000L
        NoResolutionState.recordFailure(
            account,
            "Error=ThirdPartyDeviceManagementRequired\nErrorCode=SupervisionDM",
            THIRD_PARTY_DEVICE_MANAGEMENT_REQUIRED,
            NoResolutionReason.SUPERVISION_DEVICE_MANAGEMENT_NOT_SUPPORTED,
            nowMillis = t0
        )
        assertTrue(NoResolutionState.shouldNotify(account, nowMillis = t0))

        NoResolutionState.clear(account)

        assertNull(NoResolutionState.getActiveFailure(account, nowMillis = t0 + 1_000L))
        assertTrue(NoResolutionState.shouldNotify(account, nowMillis = t0 + 1_000L))
    }
}
