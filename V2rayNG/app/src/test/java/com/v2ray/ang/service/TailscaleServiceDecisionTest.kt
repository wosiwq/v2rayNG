package com.v2ray.ang.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class TailscaleServiceDecisionTest {

    @Test
    fun nonStartCommandsStopIdleServiceWithoutLeavingForegroundShell() {
        assertEquals(
            IdleCommandAction.REPLY_AND_STOP,
            decideNonStartCommandAction(isRunning = false, isStarting = false, isStopping = false),
        )
    }

    @Test
    fun nonStartCommandsProceedWhenRunningOrStarting() {
        assertEquals(
            IdleCommandAction.PROCEED,
            decideNonStartCommandAction(isRunning = true, isStarting = false, isStopping = false),
        )
        assertEquals(
            IdleCommandAction.PROCEED,
            decideNonStartCommandAction(isRunning = false, isStarting = true, isStopping = false),
        )
        assertEquals(
            IdleCommandAction.PROCEED,
            decideNonStartCommandAction(isRunning = true, isStarting = true, isStopping = false),
        )
    }

    @Test
    fun nonStartCommandsReplyOnlyWhileStopping() {
        assertEquals(
            IdleCommandAction.REPLY_ONLY,
            decideNonStartCommandAction(isRunning = false, isStarting = false, isStopping = true),
        )
        assertEquals(
            IdleCommandAction.REPLY_ONLY,
            decideNonStartCommandAction(isRunning = true, isStarting = false, isStopping = true),
        )
        assertEquals(
            IdleCommandAction.REPLY_ONLY,
            decideNonStartCommandAction(isRunning = false, isStarting = true, isStopping = true),
        )
    }
}
