package com.raofflineproxy

import com.raofflineproxy.ui.EmulatorSupport
import com.raofflineproxy.ui.HOST_PULLING_APPS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EmulatorSupportStartGateTest {
    @Test
    fun noEmulatorAndNoArgosy_cannotStart() {
        assertFalse(EmulatorSupport.NONE.canStartProxy)
    }

    @Test
    fun argosyOnly_canStartWithoutEnabledEmulator() {
        val support = EmulatorSupport(EmulatorSupport.NONE.states, argosyInstalled = true)
        assertFalse(support.hasAnyEnabled)
        assertTrue(support.canStartProxy)
    }

    @Test
    fun hostPullingAppOnly_canStartWithoutEnabledEmulator() {
        val support = EmulatorSupport(EmulatorSupport.NONE.states, hostPullingApps = listOf(HOST_PULLING_APPS.first()))
        assertTrue(support.hostPullingAppInstalled)
        assertFalse(support.hasAnyEnabled)
        assertTrue(support.canStartProxy)
        // Read-only rows never count as installed emulators (onlyOneInstalled, Select all / none).
        assertEquals(0, support.installedCount)
    }
}
