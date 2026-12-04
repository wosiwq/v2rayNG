package com.v2ray.ang.tailscale

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CoreReloadActionTest {

    @Test
    fun changedRoutesInVpnModeRestartService() {
        assertEquals(CoreReloadAction.RESTART_SERVICE, coreReloadAction(tunRoutesChanged = true, vpnMode = true))
    }

    @Test
    fun changedRoutesOutsideVpnModeReloadInPlace() {
        assertEquals(CoreReloadAction.RELOAD_IN_PLACE, coreReloadAction(tunRoutesChanged = true, vpnMode = false))
    }

    @Test
    fun unchangedRoutesReloadInPlace() {
        assertEquals(CoreReloadAction.RELOAD_IN_PLACE, coreReloadAction(tunRoutesChanged = false, vpnMode = true))
        assertEquals(CoreReloadAction.RELOAD_IN_PLACE, coreReloadAction(tunRoutesChanged = false, vpnMode = false))
    }
}
