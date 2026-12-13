package com.v2ray.ang.core

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CoreServiceManagerReloadDecisionTest {

    @Test
    fun allowsInPlaceReloadOnlyWhenRunningAndNotReloadingOrStopping() {
        assertTrue(
            canReloadCoreInPlace(
                hasService = true,
                isRunning = true,
                isReloading = false,
                isStopping = false,
            )
        )
        assertFalse(
            canReloadCoreInPlace(
                hasService = false,
                isRunning = true,
                isReloading = false,
                isStopping = false,
            )
        )
        assertFalse(
            canReloadCoreInPlace(
                hasService = true,
                isRunning = false,
                isReloading = false,
                isStopping = false,
            )
        )
        assertFalse(
            canReloadCoreInPlace(
                hasService = true,
                isRunning = true,
                isReloading = true,
                isStopping = false,
            )
        )
        assertFalse(
            canReloadCoreInPlace(
                hasService = true,
                isRunning = true,
                isReloading = false,
                isStopping = true,
            )
        )
    }

    @Test
    fun abortsReloadAfterStopLoopWhenStopRacesInFlight() {
        assertTrue(canCompleteReloadAfterStopLoop(isStopping = false))
        assertFalse(canCompleteReloadAfterStopLoop(isStopping = true))
    }
}
