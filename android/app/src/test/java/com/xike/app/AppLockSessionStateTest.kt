package com.xike.app

import com.xike.app.feature.lock.AppLockSessionState
import com.xike.app.feature.lock.AppLockTimeout
import com.xike.app.feature.lock.LockAuthentication
import java.lang.reflect.Modifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLockSessionStateTest {
    @Test
    fun permissionResultWithoutAnExternalLaunchDoesNotLockAnActiveSession() {
        val state = AppLockSessionState().apply { isAppLocked = false }
        state.finishSystemActivity(
            operationId = "permission",
            nowMillis = 2_000L,
            timeout = AppLockTimeout.IMMEDIATELY,
        )
        assertFalse(state.systemActivityInProgress)
        assertFalse(state.shouldLockOnForeground(2_000L, AppLockTimeout.IMMEDIATELY))
        assertNull(state.backgroundedAtMillis)
    }

    @Test
    fun permissionReturnDoesNotClearRealBackgroundTimeOrBypassTimeouts() {
        val state = AppLockSessionState().apply { isAppLocked = false }
        state.recordBackgrounded(1_000L)
        state.finishSystemActivity(
            operationId = "permission",
            nowMillis = 2_000L,
            timeout = AppLockTimeout.IMMEDIATELY,
        )
        assertEquals(1_000L, state.backgroundedAtMillis)
        assertTrue(state.shouldLockOnForeground(2_000L, AppLockTimeout.IMMEDIATELY))
        assertFalse(state.shouldLockOnForeground(60_999L, AppLockTimeout.ONE_MINUTE))
        assertTrue(state.shouldLockOnForeground(61_000L, AppLockTimeout.ONE_MINUTE))
    }

    @Test
    fun permissionReturnCannotUnlockADeviceLockedDuringThePrompt() {
        val state = AppLockSessionState().apply { isAppLocked = false }
        state.recordDeviceLocked()
        state.finishSystemActivity(
            operationId = "permission",
            nowMillis = 2_000L,
            timeout = AppLockTimeout.THIRTY_MINUTES,
        )
        assertTrue(state.isAppLocked)
        AppLockTimeout.entries.forEach { assertTrue(state.shouldLockOnForeground(2_000L, it)) }
    }

    @Test
    fun unlockedSessionWithoutBackgroundingStaysUnlockedForEveryTimeout() {
        val state = AppLockSessionState().apply { isAppLocked = false }

        AppLockTimeout.entries.forEach { timeout ->
            assertFalse(state.shouldLockOnForeground(10_000L, timeout))
        }
    }

    @Test
    fun coldAndManuallyLockedSessionsRequireAuthenticationWithoutBackgrounding() {
        val state = AppLockSessionState()
        assertTrue(state.shouldLockOnForeground(10_000L, AppLockTimeout.THIRTY_MINUTES))

        state.isAppLocked = false
        state.isAppLocked = true
        assertTrue(state.shouldLockOnForeground(10_000L, AppLockTimeout.THIRTY_MINUTES))
    }

    @Test
    fun unlockedSessionLocksOnlyAfterItsBackgroundTimeout() {
        val state = AppLockSessionState().apply { isAppLocked = false }
        state.recordBackgrounded(1_000L)

        assertTrue(state.shouldLockOnForeground(1_000L, AppLockTimeout.IMMEDIATELY))
        assertFalse(state.shouldLockOnForeground(60_999L, AppLockTimeout.ONE_MINUTE))
        assertTrue(state.shouldLockOnForeground(61_000L, AppLockTimeout.ONE_MINUTE))
    }

    @Test
    fun viewModelIsPubliclyConstructibleByLifecycleFactory() {
        val viewModelClass = AppLockSessionState::class.java

        assertTrue(Modifier.isPublic(viewModelClass.modifiers))
        assertTrue(Modifier.isPublic(viewModelClass.getConstructor().modifiers))
    }

    @Test
    fun systemActivityRoundTripDoesNotLockAnUnlockedSession() {
        val state = AppLockSessionState().apply { isAppLocked = false }

        state.beginSystemActivity()
        state.recordBackgrounded(12_000L)

        assertTrue(state.systemActivityInProgress)
        assertNull(state.backgroundedAtMillis)

        state.finishSystemActivity()
        assertFalse(state.systemActivityInProgress)
        assertNull(state.backgroundedAtMillis)
        assertFalse(state.shouldLockOnForeground(18_000L, AppLockTimeout.IMMEDIATELY))

        state.recordBackgrounded(18_000L)
        assertEquals(18_000L, state.backgroundedAtMillis)
        assertTrue(state.shouldLockOnForeground(18_000L, AppLockTimeout.IMMEDIATELY))
    }

    @Test
    fun systemActivityReturnDoesNotUnlockAnAlreadyLockedSession() {
        val state = AppLockSessionState()
        state.beginSystemActivity()
        state.recordBackgrounded(12_000L)
        state.finishSystemActivity()

        assertTrue(state.shouldLockOnForeground(18_000L, AppLockTimeout.IMMEDIATELY))
    }

    @Test
    fun leavingSystemPickerKeepsTheBackgroundTimerAfterItsResult() {
        val state = AppLockSessionState().apply { isAppLocked = false }
        state.beginSystemActivity()
        state.recordBackgrounded(1_000L)
        state.interruptSystemActivity(5_000L)
        state.recordBackgrounded(8_000L)
        state.finishSystemActivity()

        assertFalse(state.systemActivityInProgress)
        assertEquals(5_000L, state.backgroundedAtMillis)
        assertTrue(state.shouldLockOnForeground(5_000L, AppLockTimeout.IMMEDIATELY))
        assertFalse(state.shouldLockOnForeground(64_999L, AppLockTimeout.ONE_MINUTE))
        assertTrue(state.shouldLockOnForeground(65_000L, AppLockTimeout.ONE_MINUTE))
    }

    @Test
    fun repeatedInterruptionDoesNotRestartTheBackgroundTimer() {
        val state = AppLockSessionState().apply { isAppLocked = false }
        state.beginSystemActivity()
        state.interruptSystemActivity(5_000L)
        state.interruptSystemActivity(20_000L)
        state.finishSystemActivity()

        assertEquals(5_000L, state.backgroundedAtMillis)
        assertTrue(state.shouldLockOnForeground(65_000L, AppLockTimeout.ONE_MINUTE))
    }

    @Test
    fun deviceLockImmediatelyLocksForEveryBackgroundTimeout() {
        AppLockTimeout.entries.forEach { timeout ->
            val state = AppLockSessionState().apply { isAppLocked = false }
            state.recordBackgrounded(1_000L)
            state.recordDeviceLocked()

            assertTrue(state.shouldLockOnForeground(1_001L, timeout))
        }
    }

    @Test
    fun deviceLockDuringSystemActivityCannotBeClearedByItsResult() {
        val state = AppLockSessionState().apply { isAppLocked = false }
        state.beginSystemActivity()
        state.recordDeviceLocked()
        state.finishSystemActivity()

        assertFalse(state.systemActivityInProgress)
        assertTrue(state.shouldLockOnForeground(1_001L, AppLockTimeout.THIRTY_MINUTES))
    }

    @Test
    fun deviceLockInvalidatesAuthenticationStartedBeforeIt() {
        LockAuthentication.entries.forEach { action ->
            var canceled = 0
            val state = AppLockSessionState().apply { onCancelAuthentication = { canceled++ } }
            state.beginAuthentication(action)
            assertTrue(state.isCurrentAuthentication())

            state.recordDeviceLocked()
            assertFalse(state.isCurrentAuthentication())
            assertFalse(state.authenticationInProgress)
            assertEquals(null, state.authenticationAction)
            assertEquals(1, canceled)
            assertTrue(state.isAppLocked)
        }
    }

    @Test
    fun freshAuthenticationAfterDeviceLockIsAcceptedOnlyOnce() {
        val state = AppLockSessionState()
        state.recordDeviceLocked()
        state.beginAuthentication(LockAuthentication.UNLOCK)
        assertTrue(state.isCurrentAuthentication())

        state.authenticationInProgress = false
        assertFalse(state.isCurrentAuthentication())
    }

    @Test
    fun unobservableSystemActivityRequiresAuthenticationEvenWithLongTimeout() {
        val state = AppLockSessionState().apply { isAppLocked = false }
        state.beginSystemActivity(watchTaskVisibility = false, requireAuthenticationOnReturn = true)
        state.recordBackgrounded(1_000L)
        assertTrue(state.shouldLockOnForeground(2_000L, AppLockTimeout.THIRTY_MINUTES))

        state.finishSystemActivity()
        assertTrue(state.isAppLocked)
        assertFalse(state.systemActivityInProgress)
    }

    @Test
    fun crossTaskPickerHasBoundedExemptionForEveryTimeout() {
        AppLockTimeout.entries.forEach { timeout ->
            val state = AppLockSessionState().apply { isAppLocked = false }
            state.beginSystemActivity(
                watchTaskVisibility = false,
                operationId = "media-picker",
                startedAtMillis = 1_000L,
            )
            state.recordBackgrounded(1_000L)
            if (timeout != AppLockTimeout.IMMEDIATELY) {
                assertFalse(
                    state.shouldLockOnForeground(1_000L + timeout.durationMillis - 1, timeout)
                )
            }
            val expiredAt = 1_000L + timeout.durationMillis
            assertTrue(state.shouldLockOnForeground(expiredAt, timeout))
            state.finishSystemActivity(
                operationId = "media-picker",
                nowMillis = expiredAt,
                timeout = timeout,
            )
            assertTrue(state.isAppLocked)
        }
    }

    @Test
    fun resultChecksTimeoutEvenWhenCallerNeverStopped() {
        val state = AppLockSessionState().apply { isAppLocked = false }
        state.beginSystemActivity(false, operationId = "picker", startedAtMillis = 1_000L)
        state.finishSystemActivity(
            operationId = "picker",
            nowMillis = 61_000L,
            timeout = AppLockTimeout.ONE_MINUTE,
        )
        assertTrue(state.isAppLocked)
    }

    @Test
    fun quickResultAndFailedLaunchDoNotRetainConservativeTimers() {
        val state = AppLockSessionState().apply { isAppLocked = false }
        state.beginSystemActivity(false, operationId = "picker", startedAtMillis = 1_000L)
        state.finishSystemActivity(
            operationId = "picker",
            nowMillis = 60_999L,
            timeout = AppLockTimeout.ONE_MINUTE,
        )
        assertFalse(state.isAppLocked)
        assertFalse(state.shouldLockOnForeground(100_000L, AppLockTimeout.ONE_MINUTE))
        state.beginSystemActivity(false, operationId = "failed", startedAtMillis = 100_000L)
        state.finishSystemActivity(
            resultReceived = false,
            operationId = "failed",
            nowMillis = 100_000L,
            timeout = AppLockTimeout.IMMEDIATELY,
        )
        assertFalse(state.isAppLocked)
    }

    @Test
    fun repeatedOperationCannotResetItsEarliestUnobservableStart() {
        val state = AppLockSessionState().apply { isAppLocked = false }
        state.beginSystemActivity(false, operationId = "picker", startedAtMillis = 1_000L)
        state.beginSystemActivity(false, operationId = "picker", startedAtMillis = 50_000L)
        state.finishSystemActivity(
            operationId = "picker",
            nowMillis = 51_000L,
            timeout = AppLockTimeout.ONE_MINUTE,
        )
        assertTrue(state.shouldLockOnForeground(61_000L, AppLockTimeout.ONE_MINUTE))
    }

    @Test
    fun freshAuthenticationSupersedesOldResultWithoutRevivingBackgroundExemption() {
        val state = AppLockSessionState().apply { isAppLocked = false }
        state.beginSystemActivity(false, operationId = "old", startedAtMillis = 1_000L)
        assertTrue(state.shouldLockOnForeground(61_000L, AppLockTimeout.ONE_MINUTE))
        state.unlockAfterAuthentication()
        state.beginSystemActivity(false, operationId = "new", startedAtMillis = 62_000L)
        state.finishSystemActivity(
            operationId = "new",
            nowMillis = 63_000L,
            timeout = AppLockTimeout.ONE_MINUTE,
        )
        assertFalse(state.systemActivityInProgress)
        state.recordBackgrounded(64_000L)
        state.finishSystemActivity(
            operationId = "old",
            nowMillis = 124_000L,
            timeout = AppLockTimeout.ONE_MINUTE,
        )
        assertEquals(64_000L, state.backgroundedAtMillis)
        assertTrue(state.shouldLockOnForeground(124_000L, AppLockTimeout.ONE_MINUTE))
    }

    @Test
    fun cancelledMediaPickerDoesNotLeaveBackgroundExemptionBehind() {
        val state = AppLockSessionState().apply { isAppLocked = false }
        state.beginSystemActivity(
            watchTaskVisibility = false,
            operationId = "media-picker",
            startedAtMillis = 1_000L,
        )
        state.recordBackgrounded(1_000L)
        // Cancellation still delivers an Activity result and completes the operation.
        state.finishSystemActivity(
            operationId = "media-picker",
            nowMillis = 2_000L,
            timeout = AppLockTimeout.ONE_MINUTE,
        )

        assertFalse(state.shouldLockOnForeground(60_000L, AppLockTimeout.IMMEDIATELY))
        state.recordBackgrounded(61_000L)
        assertTrue(state.shouldLockOnForeground(61_000L, AppLockTimeout.IMMEDIATELY))
    }

    @Test
    fun knownInterruptionUsesActualBackgroundTimeAndCannotReviveExemption() {
        val state = AppLockSessionState().apply { isAppLocked = false }
        state.beginSystemActivity(false, operationId = "first", startedAtMillis = 1_000L)
        state.beginSystemActivity(false, operationId = "second", startedAtMillis = 2_000L)
        state.interruptSystemActivity(61_000L)
        assertFalse(state.shouldLockOnForeground(62_000L, AppLockTimeout.ONE_MINUTE))
        state.finishSystemActivity(
            operationId = "first",
            nowMillis = 62_000L,
            timeout = AppLockTimeout.ONE_MINUTE,
        )
        assertFalse(state.systemActivityInProgress)
        assertFalse(state.isAppLocked)
        state.finishSystemActivity(
            operationId = "second",
            nowMillis = 121_000L,
            timeout = AppLockTimeout.ONE_MINUTE,
        )
        assertTrue(state.isAppLocked)
    }

    @Test
    fun leavingCrossTaskPickerStillUsesBackgroundTimeout() {
        val state = AppLockSessionState().apply { isAppLocked = false }
        state.beginSystemActivity(watchTaskVisibility = false, operationId = "media-picker")
        state.interruptSystemActivity(5_000L)
        state.finishSystemActivity(operationId = "media-picker")

        assertTrue(state.shouldLockOnForeground(5_000L, AppLockTimeout.IMMEDIATELY))
        assertFalse(state.shouldLockOnForeground(64_999L, AppLockTimeout.ONE_MINUTE))
        assertTrue(state.shouldLockOnForeground(65_000L, AppLockTimeout.ONE_MINUTE))
    }

    @Test
    fun deviceLockDuringCrossTaskPickerStillRequiresAuthentication() {
        val state = AppLockSessionState().apply { isAppLocked = false }
        state.beginSystemActivity(watchTaskVisibility = false, operationId = "media-picker")
        state.recordDeviceLocked()
        state.finishSystemActivity(operationId = "media-picker")

        assertTrue(state.shouldLockOnForeground(5_000L, AppLockTimeout.THIRTY_MINUTES))
    }

    @Test
    fun failedUnobservableLaunchDoesNotLockAnUnlockedSession() {
        val state = AppLockSessionState().apply { isAppLocked = false }
        state.beginSystemActivity(watchTaskVisibility = false, requireAuthenticationOnReturn = true)
        state.finishSystemActivity(resultReceived = false)

        assertFalse(state.shouldLockOnForeground(2_000L, AppLockTimeout.IMMEDIATELY))
        assertFalse(state.systemActivityInProgress)
        state.recordBackgrounded(3_000L)
        assertTrue(state.shouldLockOnForeground(3_000L, AppLockTimeout.IMMEDIATELY))
    }

    @Test
    fun anotherOperationCannotClearAnUnobservableOperationsAuthenticationRequirement() {
        val state = AppLockSessionState().apply { isAppLocked = false }
        state.beginSystemActivity(false, true, "camera")
        state.beginSystemActivity(true, false, "gallery")
        state.finishSystemActivity(resultReceived = false, operationId = "gallery")

        assertTrue(state.shouldLockOnForeground(2_000L, AppLockTimeout.THIRTY_MINUTES))
        state.finishSystemActivity(operationId = "camera")
        assertTrue(state.isAppLocked)
        assertFalse(state.systemActivityInProgress)
    }

    @Test
    fun repeatedLaunchesRetainTheRequirementUntilAllResultsReturn() {
        val state = AppLockSessionState().apply { isAppLocked = false }
        state.beginSystemActivity(false, true, "camera")
        state.beginSystemActivity(true, false, "camera")
        state.finishSystemActivity(operationId = "camera")
        state.isAppLocked = false

        assertTrue(state.shouldLockOnForeground(2_000L, AppLockTimeout.THIRTY_MINUTES))
        state.finishSystemActivity(operationId = "camera")
        assertTrue(state.isAppLocked)
        assertFalse(state.systemActivityInProgress)
    }
}
