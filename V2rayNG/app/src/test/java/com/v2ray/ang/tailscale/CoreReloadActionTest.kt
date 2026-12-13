package com.v2ray.ang.tailscale

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CoreReloadActionTest {

    @Test
    fun changedRoutesInVpnModeRestartService() {
        assertEquals(
            CoreReloadAction.RESTART_SERVICE,
            coreReloadAction(tunRoutesChanged = true, vpnMode = true, rootMode = false),
        )
    }

    @Test
    fun changedRoutesOutsideVpnModeReloadInPlace() {
        assertEquals(
            CoreReloadAction.RELOAD_IN_PLACE,
            coreReloadAction(tunRoutesChanged = true, vpnMode = false, rootMode = false),
        )
    }

    @Test
    fun changedRoutesInRootModeReloadInPlace() {
        assertEquals(
            CoreReloadAction.RELOAD_IN_PLACE,
            coreReloadAction(tunRoutesChanged = true, vpnMode = true, rootMode = true),
        )
    }

    @Test
    fun unchangedRoutesReloadInPlace() {
        assertEquals(
            CoreReloadAction.RELOAD_IN_PLACE,
            coreReloadAction(tunRoutesChanged = false, vpnMode = true, rootMode = false),
        )
        assertEquals(
            CoreReloadAction.RELOAD_IN_PLACE,
            coreReloadAction(tunRoutesChanged = false, vpnMode = false, rootMode = false),
        )
    }

    @Test
    fun startReloadsCoreOnlyWhenItsConfigLacksTailscale() {
        assertEquals(true, needsCoreReloadOnStart(coreHasTailscale = false))
        assertEquals(false, needsCoreReloadOnStart(coreHasTailscale = true))
    }
}
